# 02 — Architektura

## Současná hranice modulů

```mermaid
flowchart LR
  Service[Quarkus služba] --> Runtime[openbank-libs-runtime]
  Runtime --> Domain[openbank-libs-domain]
  Finance[openbank-libs-finance] --> Domain
  Fincrime[openbank-libs-fincrime]
  Restriction[openbank-libs-restriction] --> Domain
  Legacy[openbank-libs kompatibilitní zastřešení] --> Runtime
  Legacy --> Domain
  Runtime --> DocsResource[DocsResource /q/openbank/docs]
  DocsResource --> DocsCatalog[DocsCatalog a ClasspathMarkdownLoader]
  DocsCatalog --> ServiceDocs[docs/*.md v JARu služby]
```

`openbank-libs-domain` obsahuje sdílené doménové primitivy a porty. Jeho build definuje hranici bez frameworku; modul nesmí importovat Quarkus ani CDI. `openbank-libs-runtime` obsahuje frameworkové adaptéry, HTTP resource a CDI zapojení. Konzumentům exportuje doménové typy. Kořenový `openbank-libs` zůstává kompatibilitním zastřešením starších závislostí; zdrojové kódy knihovny již nevlastní.

Doménový runtime ponechává pouze Jackson anotace existujících identifikátorů; JSON engine a Kotlin reflection vlastní explicitně `openbank-libs-runtime`. Tvar identifikátorů na drátě se nemění. Testy používající serializaci nebo reflection deklarují tyto závislosti ve vlastním testovacím scope. Samostatný konzument domény, který tyto nástroje používá, je musí deklarovat sám; konzumenti runtime a kompatibilitního zastřešení je nadále získávají z runtime. Úloha `:openbank-libs-domain:verifyDomainRuntimeDependencies`, zapojená do `check`, ověřuje skutečně vyřešené tranzitivní artefakty a odmítá návrat enginu či reflection do doménového runtime.

`openbank-libs-finance` používá z doménového jádra `BusinessCalendar` a `BusinessDayConvention` pro finanční harmonogramy. Vlastní enum pro to nemá; pravidla harmonogramu berou přímo enum z jádra. `UNADJUSTED` ponechá datum beze změny i o svátku; pořadí a chování čtyř dosavadních konvencí zůstává stejné. Zavírací dny kalendáře a případné mimořádné svátky vstupují do otisku harmonogramu, takže jejich změna může změnit jeho verzi.

Služba vlastní dokumenty v `src/main/resources/docs/`. Společná Gradle konvence při `processResources` vytvoří `00-build.md` a zabalí jej vedle ručně psaných Markdown souborů. `ClasspathMarkdownLoader` čte tyto zdroje z classpath, `DocsCatalog` vybírá jazykové varianty a počítá otisky, `DocsResource` publikuje index, metadata a dokumenty z běžícího buildu. Admin UI čte běžící endpoint přes Kubernetes discovery. Zobrazená dokumentace služby tak odpovídá nasazenému image.

Samotný `openbank-libs` nemá běžící endpoint. Jeho kořenová složka `docs/` je snímkem zabaleným do image Admin UI. Pro aktuální chování za běhu čtěte zdrojové moduly a `/q/openbank/docs` příslušné služby.

## Build a kompatibilita

Kořenový build používá Gradle subprojekty. Služby zpravidla deklarují `implementation(project(":openbank-libs-runtime"))`, starší konzumenti mohou používat zastřešující modul. Autoritativní verze závislostí jsou v `openbank-libs/gradle/libs.versions.toml`; Gradle konvence v `build-logic/src/main/kotlin/`. Release verze každé služby je v jejím `version.txt`.

Sdílené knihovny a služby používají Quarkus **3.40.1.1 LTS** ze stejného katalogu. Frameworkové závislosti runtime, testovacích a Temporal adaptérů zachovávají dosavadní rozsah závislostí; doménové jádro zůstává bez frameworku. Sdílená Micrometer API používají platformní verzi **1.17.1**. Bezpečnostní přepisy verzí musí zachovat alespoň opravené verze platformy. [Postup upgradu a rollbacku](../../docs/runbooks/quarkus-lts-upgrade.md) popisuje kontroly kompatibility a podmínky nasazení.

## Čtyři oči: shrnutí schvalované operace

`AuthorizeInterceptor` (`openbank-libs-runtime`, ADR-0155) pozdrží operaci, kterou OPA označí `four_eyes_required`, vrátí 202 s `approvalId` a schválení naváže na otisk přesného požadavku (endpoint + argumenty, #11675). Ke schválení ukládá i čitelné `summary` pro schvalovatele.

- **Výchozí chování:** služba bez vlastního rendereru dostane obecné shrnutí — akci, endpoint, resource a argumenty s redigovanými poli podobnými přihlašovacím údajům (`password`, `token`, `pin` …), s odstraněnými řídicími znaky. Nikdy se nezkracuje: požadavek, jehož shrnutí přesáhne limit úložiště (8192 znaků v Redis, 1024 v úložištích nad Postgres), se odmítne (422).
- **`ApprovalSummaryRenderer` (volitelné):** služba může dodat CDI bean s `suspend fun render(action, resourceId, arguments): String?`. Interceptor mu předá tytéž obchodní argumenty, které pokrývá otisk požadavku, a jeho výstup (zploštěný a se stejným limitem) nahradí obecné shrnutí. Volá se při každém navázání požadavku (i při opakování s `X-Approval-Id`), uloží se ale jen při vytvoření schválení — schvalovatel tedy čte shrnutí toho, co bylo navázáno, nikdy znovu odvozené. `null` ponechá obecné shrnutí pro akce, které renderer nepokrývá.
- **Selhání:** výjimka z rendereru volání odmítne (503, `PolicyDecisionException`) — schválení se nevydá s chybějícím shrnutím ani s obecným výpisem argumentů, který renderer nahrazuje.
- **Shrnutí je informativní:** o shodě opakovaného požadavku rozhoduje pouze otisk, nikdy text shrnutí.
- **Osobní údaje:** shrnutí vidí operátoři, takže v něm smí být jen to, co schvalovatel potřebuje k rozpoznání cíle. Účty a IBAN maskujte (např. poslední 4 znaky), klíče nikdy nevypisujte (stačí krátký otisk SHA-256), žádná tajemství, hodnoty od volajícího ověřte podle očekávaného tvaru, jinak je nevypisujte. Příklad: `ScaApprovalSummaryRenderer` v sca-service.

## Vlastnictví topicu sazeb ČNB

`openbank-libs-domain` mapuje `openbank.fx.cnb-policy-rate.published` na `fx-service` v `TopicProducers`. Tím zaznamenává producenta pro sdílenou analytiku a kontroly správy; knihovna událost sama nepublikuje ani neodebírá. Producentem je cesta příjmu sazeb ve FX, zatímco risk engine a audit-service odebírají fakta a auditní stopu. Při přejmenování topicu nebo změně vlastníka aktualizujte i mapování.

`TopicProducers` mapuje sdílený topik `openbank.oversight-triggers` na `multiple-producers`, protože do něj aml-service i sanctions-service publikují nezávislé požadavky na kontrolu. Audit-service odebírá stejný topik, aby se tyto požadavky staly součástí auditní stopy. Sdílené mapování eviduje vlastnictví; samo události nepublikuje ani neodebírá.

## Producenti zapínaní při buildu

`RedisApprovalStoreProducer` (`ApprovalStore` pro čtyři oči, zapíná `openbank.approval.store: redis`) a `OpaPolicyDecisionPointProducer` (PDP pro OPA sidecar, zapíná `openbank.authz.opa-pdp-producer.enabled: true`) jsou podmíněné `@IfBuildProperty` a bez vlastnosti vypnuté. Ani jeden není `@DefaultBean`: služba, která je zapne a zároveň si ponechá vlastního producenta, neprojde `quarkusBuild` kvůli nejednoznačné závislosti. Na přítomnosti beanu záleží, protože `AuthorizeInterceptor` zapíná čtyři oči, jakmile `ApprovalStore` existuje.

## Dočasné povýšení do právních rolí (ADR-0406)

Augmentor identity v Legal Process připojí povýšení uložené v databázi k bezpečnostní identitě na straně serveru. `AuthorizeInterceptor` předá do OPA id povýšení, konec platnosti, role a režim přístupu. Sdílená politika tyto atributy ověří a přístup s povýšením omezí na nastavené role a akce. Povýšení READ omezuje jen to, co samo přidává: akce s názvem `.read`, `.list` nebo `.search`, kterou tatáž osoba smí i bez povýšených rolí, zůstává povolená. Account a Balance vlastní záznam nemají. Každé běžné povýšení si ověřují u Legal Process a nechávají tam zapsat každé použití.

Při omezeném povýšení (ADR-0406 D7) předává `AuthorizeInterceptor` z ověřeného záznamu
příznak omezení, souhlas druhého administrátora, čas udělení a `admin_elevation_restricted_case_id`.
Žadatel uvádí v poli `caseId` UUID jednoho spisu. Schvalovatel musí potvrdit `restricted: true`
a přesně toto UUID. Politika ověřuje vazbu na spis, schválení a lhůtu nejvýše 30 minut.
Služba Legal Process pak povolí jen čtení schváleného spisu. Před stránkováním, započtením
výsledků nebo stažením přílohy musí prokázat, že daná položka patří výhradně k tomuto spisu.
Doručenky společné více spisům nebo bez vazby, soudní oznámení a nespárované povinnosti
zůstanou skryté. Samotný podnět soudu k prokázání vazby nestačí. Pravidla běžných rolí se nemění.

Řetězec auditních záznamů zahrnuje `scope_case_id` i u seznamu. Samostatné `case_id` pochází
výhradně z URL. Služby Account a Balance při povýšení pro jeden spis neobdrží rozsah ani role.
Interní operace `live` i `uses` odmítnou povýšení vázané na spis. Před aktualizací ukončete
stávající povýšení a vyřiďte čekající žádosti. Ponechte funkci vypnutou, dokud vazbu na jeden
spis nevynucují všechny komponenty, které oprávnění čtou. Starší replika by mohla zpřístupnit
všechny spisy. Staré omezené povýšení bez vazby na spis neposkytuje žádný přístup.

## Volitelný backend úložiště objektů

`PostgresBlobStore` a `ObjectStoreBlobRepository` používají Hibernate Reactive Panache. `openbank-libs-runtime` deklaruje rozšíření Panache pro Kotlin jako `compileOnly`, takže služba s jiným backendem úložiště objektů Panache nepřebírá do runtime classpath. Adaptér i jeho CDI repository se zapnou pouze tehdy, když je build-time vlastnost `openbank.objectstore.backend=postgres` výslovně nastavena (`@IfBuildProperty`, `enableIfMissing=false`). Služba zvolící S3 nemá Postgres repository bean ve svém CDI kontejneru a může běžet bez tříd Panache. ORM může sdílenou entitu přesto indexovat; startup warm-up ji přeskočí, pokud Postgres adaptér není aktivní.

Služba používající Postgres musí přidat runtime závislost Panache a vlastní migraci pro `object_store_blobs`. Document-service volí Postgres a tabulku vytváří migrací `V4__add_object_store_blobs.sql`; customer-edge volí S3 a sama dodává závislost AWS SDK.

## Trace kontext outboxu

`PanacheOutboxEntityTraced` (libs-runtime) rozšiřuje entitu outboxu v2 o nullable sloupec `trace_context` s W3C `traceparent`, který při zápisu řádku zachytí `TraceparentCapture`. `OutboxEntry.traceparent` ho přenese do dispatcheru a `OutboxKafkaHeaders` ho vydá jako Kafka hlavičku `traceparent`. Služba ho přebírá dobrovolně spolu s migrací `ALTER TABLE ... ADD COLUMN trace_context TEXT`; základy v1 a v2 se nemění, protože namapovaný sloupec, který tabulka nemá, shodí každý SELECT.

## Slovník kanálu vlastních převodů banky (ADR-0344, fáze 1b)

`openbank-libs-iso20022` drží slovník kanálu vlastních převodů banky, aby jej swift-service i treasury pojmenovávaly stejně:
- `InstitutionTransferRail` je CERTIS, TARGET2 nebo SWIFT, každý se svou měnou a kódem clearingového systému pro pacs.009.
- `InstitutionTransferStatus` je životní cyklus převodu. Publikují se jen ACCEPTED, SENT, SETTLED a REJECTED (kontrakt 9.2).
- Builder a reader pro pacs.009 validují proti přiloženému XSD `pacs.009.001.08`.

Sdílená tabulka `TopicProducers` v `openbank-libs-domain` přiřazuje topik `openbank.swift.institution-transfers` službě swift-service. Podle ní audit-service označuje záznamy, které z tohoto topiku čte.

`TopicProducers` přiřazuje `openbank.delegation.mcp-client-events` službě delegation-service (ADR-0384 D2, #16605): životní cyklus zákaznických MCP připojení a nouzové pozastavení klienta, které čte audit-service.

`TopicProducers` přiřazuje `openbank.delegation.payment-proposal-events` službě delegation-service (ADR-0383 D6, #16590). audit-service jej odebírá dřív, než producent začne publikovat; `rules.yaml` vede topik jako výjimku consumer-first, dokud ji PR producenta neodstraní.

`TopicProducers` přiřazuje `openbank.psd2.payment.events` službě psd2-service (#15016), takže audit-service umí uvést zdroj každého kroku platby zadané třetí stranou.

`TopicProducers` přiřazuje `openbank.accounts.account.status-changed` a `openbank.accounts.savings-withdrawal.approved` službě account-service (#9073); audit-service a analytics-sink je odebírají dřív, než producent přepne.

`TopicProducers` také přiřazuje topik `openbank.tpp.registry.event` službě tpp-registry-service, takže audit-service může označit změny registru TPP (registrace, zařazení na blacklist), které zapisuje do auditní stopy.

## Český domácí účet na IBAN

`CzechDomesticIban.fromAccountNumber(accountNumber, bankCode)` v `openbank-libs-domain` (balíček `account`) převádí české číslo účtu (`[předčíslí-]základ`) a čtyřmístný kód banky na IBAN podle ISO 13616 (`CZkk` + kód banky + předčíslí doplněné nulami na 6 číslic + základ doplněný na 10 číslic, kontrolní číslice mod 97). Mezery se ignorují. Nečíselný vstup, předčíslí delší než 6 nebo základ delší než 10 číslic, prázdná část kolem pomlčky nebo více pomlček vrací `null`, nikdy výjimku. Funkce ověřuje jen tvar a kontrolní číslice, ne existenci účtu ani kód banky v číselníku ČNB. Používá ji customer-edge pro domácí platby.
