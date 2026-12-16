# Architektura

## Hexagonální vrstvy (ADR-0002)

```
domain/            čistý Kotlin, NULA frameworkových importů
  model/           DocumentTemplate, Document, SignatureCeremony (+ Signer), enumy
  event/           DocumentTemplatePublished, DocumentGenerated, DocumentSigned, SignatureCeremonyCompleted
application/
  port/in/         DocumentTemplateUseCase, DocumentRenderUseCase, DocumentQueryUseCase, SignatureCeremonyUseCase
  port/out/        TemplateRepositoryPort, DocumentRepositoryPort, CeremonyRepositoryPort,
                   ObjectStorePort, TemplateRenderPort, PdfRenderPort, SignatureSealPort, DocumentOutboxRepository
  usecase/         DocumentTemplateService, DocumentRenderService, DocumentQueryService, SignatureCeremonyService
infrastructure/
  rest/            DocumentResource, SignatureCeremonyResource (+ dto)
  persistence/     entity, Panache reactive repozitáře, mappery
  render/          HandlebarsTemplateRenderer, HttpPdfRenderAdapter, PdfBoxPadesSealAdapter
  client/          ScaChallengeClient, ScaVerificationAdapter (integrace se sca-service, ADR-0021/0162 D4)
  kafka/ outbox/   KafkaDocumentOutboxEventPublisher, DocumentOutboxDispatcher, DocumentOutboxBacklogGauge
  authz/           AuthzProducer (OPA PDP)
```

Doménová vrstva importuje pouze JDK (`java.time`, `java.util`, `java.security.MessageDigest`) — žádný
Quarkus, Jakarta ani Panache. Napojení na framework žije výhradně v `infrastructure/`.

## Skutečné adaptéry za stabilními porty

Každý port má skutečný, neplacholderový produkční adaptér — nic zde není no-op:

| Port | Adaptér | Poznámka |
|---|---|---|
| `TemplateRenderPort` | `HandlebarsTemplateRenderer` — Handlebars.java, bez vlastních helperů, výchozí HTML escapování | bezlogické podle smlouvy (ADR-0162 D2): žádné spouštění libovolného kódu |
| `PdfRenderPort` | `HttpPdfRenderAdapter` — HTTP volání na `openbank-document-renderer` (WeasyPrint, výchozí) nebo Gotenberg (opt-in, `openbank.render.profile`) | ohraničené connect/request timeouty (ADR-0162 D3) |
| `ObjectStorePort` | Sdílený adaptér z `openbank-libs-runtime` (ADR-0161): `PostgresBlobStore` (vývoj/výchozí) nebo `S3ObjectStore` (produkce, Object Lock WORM) | volí se přes `openbank.objectstore.backend` |
| `SignatureSealPort` | `PdfBoxPadesSealAdapter` — skutečná PAdES-B pečeť (Apache PDFBox + BouncyCastle CMS), ve vývoji efemérní self-signed certifikát (hlasitý `WARN`), v produkci nakonfigurovaný PKCS12 keystore | fáze 2 = EU DSS PAdES-LTA s QSeal/HSM klíčem (ADR-0007/0162 D4) |

## Tok generování

1. `DocumentRenderService.render` najde **publikovanou** šablonu (`findPublished`).
2. `TemplateRenderPort.renderHtml` vloží datovou mapu do těla (HTML-escapováno).
3. `PdfRenderPort.htmlToPdf` vytvoří bajty; `ObjectStorePort.put` je uloží pod `documents/<id>`.
4. `Document` (adresovaný obsahem přes `Document.sha256`) je uložen **spolu s** outbox řádkem
   `DocumentGenerated` v jedné transakci (transakční outbox, ADR-0050).
5. `DocumentOutboxDispatcher` odesílá outbox řádky do Kafky na časovači, s resilience stackem
   (circuit breaker / retry / bulkhead / timeout). `DocumentOutboxBacklogGauge` publikuje metriku
   backlogu (`openbank.outbox.backlog`, tag `service="document"`).

## Tok podpisu

`SignatureCeremonyService.openCeremony` sestaví seřazený seznam podepisujících a otevře ceremonii
(`DRAFT → PENDING`). Rozhodnutí `SIGNED` musí nejdřív projít SCA ověřením (`ScaVerificationAdapter` →
`openbank-sca-service`: výzva musí být `COMPLETED` a patřit danému podepisujícímu, poté je spotřebována
přes `consume`, aby stejný důkaz nešlo znovu přehrát) a musí přijít od dalšího podepisujícího v pořadí
(rozhodnutí mimo pořadí je odmítnuto). `recordDecision` rozhodnutí aplikuje; jakmile podepíší všichni,
ceremonie dosáhne `COMPLETED` **pouze pokud** se nejdřív úspěšně zapečetí uložené bajty přes
`PdfBoxPadesSealAdapter` — selhání zapečetění selže celé volání, takže nezapečetěný dokument nikdy nemůže
být uložen jako `COMPLETED`. Teprve poté se vydá outbox událost `SignatureCeremonyCompleted`.
`SignatureCeremonyEntity` nese sloupec `@Version` (optimistické zamykání), takže dvě souběžná rozhodnutí
nad stejnou ceremonií nahlas kolidují (422) místo tichého přepsání.

## Transport k OpenBao pro klientské podpisy

`OpenBaoClientSignatureAdapter` získává jednorázový certifikát pro klientský podpis z PKI enginu
`pki-document-signing` v OpenBao výhradně přes TLS (#18710): `openbank.signature.client-pki.bao-addr`
má výchozí hodnotu `https://openbao.vault.svc:8203` a `openbank.signature.client-pki.bao-ca-file`
určuje PEM CA, kterému se věří jen pro toto spojení (nasazení ukazuje na `ca.crt` z openbank-ca, který
už má připojený). Nastavený, ale chybějící soubor CA shodí podpisové volání, ne start služby.

## Perzistence

Repository používají Hibernate Reactive. JDBC datasource zůstává dostupný pro startovní migrace Flyway,
zatímco `quarkus.hibernate-orm.blocking=false` zabraňuje spuštění nepotřebné blokující Hibernate factory.
Přístup pro migrace je tím oddělený od vytváření reaktivních sessions. Kvůli tomuto oddělení nevypínejte
JDBC datasource ani Hibernate Reactive.

`DocumentPersistenceModeProviderVerificationTest` ověřuje nepřítomnost blokující factory, shodné
reaktivní a JDBC čtení z migrované databáze a HTTP 401 při chybějící M2M identitě.

Vlastní databáze `openbank_documents`, `generation: none`, Flyway V1..V3. Pouze outbox entita rozšiřuje
`PanacheOutboxEntity` (Hibernate sekvence `document_outbox_seq`, vytvořená ve V3 — hlídá
CI gate `hibernate-sequence-guard`); ostatní entity používají aplikačně přidělená UUID/String id.

## Seedované penzijní šablony

`DocumentTemplateSeed` seeduje všech osm šablon `pension-*` ve verzi `1.0.0` jako `DRAFT`.
Před publikací je nutná právní kontrola znění (#12392). Ostré renderování načítá jen publikované
řádky, takže vynechání ani změna `legalReviewRequired` návrh nezpřístupní. Návrhy lze kontrolovat
v náhledu. Seedování návrhu zachová existující publikovanou verzi stejného kódu; právně schválené
znění publikujte existujícím kontrolovaným postupem.

Ostré renderování odmítá také dříve publikovanou šablonu obsahující `LEGAL-REVIEW-REQUIRED`, ještě před vytvořením nebo uložením PDF. Existující řádky seedu s pevným ID se nepřepisují; data volajícího tuto kontrolu nemohou obejít.

## Propagace trace přes outbox

Řádek outboxu ukládá W3C `traceparent` požadavku, který ho zapsal (`document_outbox.trace_context`, migrace `V16`, nullable). Dispatcher publikuje záznam s hlavičkou `traceparent` a producer span navazuje na uložený kontext, takže span konzumenta se propojí s původním požadavkem místo toho, aby trace začínala na vlákně plánovače. Řádky zapsané mimo jakýkoli span hodnotu nenesou a publikují se jako dříve.

## Čtení produktového katalogu vlastní identitou služby

Čtení produktu (`ProductCatalogClient.getById`) se odesílá s pojmenovaným OIDC klientem `m2m`, který se autentizuje jako `openbank-document` (ROLE_API a
scope `catalog:read`), ne jako sdílený klient `openbank-services`. product-catalog uděluje
`catalog.read` této identitě jménem (`service-named-catalog-read`); sdílenému klientovi se samotnou
ROLE_API ho záměrně odmítá. Pokud klient v Keycloaku nemá scope `catalog:read`, čtení bude po
zapnutí vynucování autorizace v product-catalog odmítnuto. Výběr klienta hlídá
`M2mOidcClientIdentityWiringTest`.

## Projekce vlastnictví (ADR-0375 D5)

`GET /api/v1/documents/{id}/owner` odpovídá na jednu otázku — která strana dokument vlastní — a
vrací `{id, partyId}` a nic jiného. delegation-service ji volá předtím, než nad dokumentem vystaví
delegaci `OBJECT_READ`.

Má vlastní autorizační akci `document.verifyOwnership`, místo aby používala `document.read`.
`document.read` vrací celý metadatový záznam (šablonu, storage key, sha256, odkazy na případ a
produkt) a je grantovaná jiným subjektům; autorita potřebná k **vystavení** delegace nad dokumentem
nesmí zároveň umět ten dokument přečíst. OPA rozšíření novou akci připíná na
`service-account-openbank-delegation` a všem ostatním volajícím ji explicitně vetuje — to veto je
podstatné, protože základní `rest.rego` dává zákaznickému edgi celou rodinu `document.`.

404 pokrývá jak neznámý dokument, tak dokument bez zaznamenaného `partyRef`. Volající s oběma
zachází stejně a jejich rozlišení by někomu, kdo zkouší id, prozradilo, které dokumenty existují.

Co to odblokovalo: do té doby delegation-service odpovídal `UNVERIFIABLE` pro každý objektový typ
zdroje, jeho offer cesta na tom odmítá, a tak se nedal nasdílet žádný dokument — přitom čtecí cesta
pro nasdílený dokument už byla v customer-edge nasazená.


## Čtení z account-service jedou přes generovaného klienta (ADR-0319)

Dotaz na účty pro rámcovou smlouvu (`AccountServiceClient`, `GET /api/v1/accounts?partyId=…`)
je GENEROVÁN z vlastního `openapi.yaml` account-service (`openbank-client-account`). Rozhraní
přidává jen to, co je specifické pro tohoto konzumenta (config key `account-service-api`,
synthetic-taint filter, NAMED oidc-client `m2m`), a každé volání prochází fasádou
`AccountClient` — jediným místem, které klasifikuje surové `Response` account-service;
adapter zůstává fail-open stejně jako dřív (ADR-0162 D7).
