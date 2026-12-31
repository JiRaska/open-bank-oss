# openbank-mcp-service — provoz

## Kontejnerový image

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Sdílené build závislosti

`build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, Micrometer Prometheus registry a config-yaml, plus testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledný classpath se nemění. `build.gradle.kts` uvádí pouze to, co tato služba přidává.

## Klient account-service

Čtecí porty volají account-service přes klienta generovaného z jejího `openapi.yaml` (`openbank-client-account`, ADR-0319, #13169) místo ručně psaného REST klienta. `AccountDirectory` čte obě vyhledávání (`GET /api/v1/accounts/iban/{iban}` a `GET /api/v1/accounts/{accountId}`, obě downstream s `@Authorize(account.read)`) přes sdílenou fasádu `AccountClient`. Odpověď 404 stále vyvolá `NotFoundException`, takže volání nástroje je zamítnuto a nikdy se neodpoví prázdným účtem; jakýkoli jiný status nebo neúspěšné volání se propaguje beze změny. Čtení zůstávají blokující, stejně jako u předchozího klienta. Odpověď o účtu bez `id` (vyhledání podle IBAN) nebo bez `accountNumber` (vyhledání plátce pro domácí platbu) se považuje za poškozenou a volání selže.

`get_payment_confirmation` dostává id platby bez údaje o platebním schématu. Nejprve se ptá sepa-payment a na domestic-payment přejde jen tehdy, když první odpoví HTTP 404. Platba se hlásí jako nenalezená pouze tehdy, když 404 odpoví obě služby. Jakýkoli jiný status nebo neúspěšné volání ukončí volání nástroje chybou a nikdy se nevykládá jako „nenalezeno“. Volající v obou případech dostane obecné `tool error`; rozdíl je vidět v logu služby.

## Konfigurace testovacího profilu

`application.yaml` obsahuje sekci `%test`, která vypíná OIDC resource server (`quarkus.oidc.tenant-enabled`) a odchozí `oidc-client`, protože třídy `@QuarkusTest` běží bez Keycloaku. Platí pouze v testovacím profilu a nemění chování nasazené služby.

## Forky testovací úlohy

Úloha `test` běží ve dvou forcích (`maxParallelForks = 2` v `build.gradle.kts`). Každý profil `@QuarkusTest` startuje vlastní aplikaci a dev services a na CI runneru se čtyřmi vCPU tyto starty probíhaly sériově. Každý testovací port Quarkusu je efemérní a každý fork vlastní své kontejnery, takže forky nesdílejí stav. Jediný soubor, který testy dříve sdílely, pár RSA klíčů, který `OidcItKeys` zapisuje do `build/customer-tenant-it-keys`, je nyní veden pro každý Gradle test worker zvlášť: se sdíleným adresářem si dva forky navzájem přepisovaly klíče a fork podepisoval tokeny, kterým jeho vlastní konfigurace nedůvěřovala. Forky mohou při ukončení také zalogovat `409 a prune operation is already running`. To pochází ze shutdown hooku Testcontainers, který uklízí ve chvíli, kdy totéž dělá druhý fork, a výsledek žádného testu to nemění. Mění se tím doba trvání buildu, nikoli to, co který test ověřuje, ani chování nasazené služby.

## Obchodní vlastnictví inzerované přes tools/list

Identita `service` nástroje se nemění. Její `domain` je kanonický anglický zobrazovaný
label z taxonomie a governance deklarací služeb zabalených v tomto image
(ADR-0364), nikoli nezávisle udržovaná MCP kategorie. Čtení účtů, zůstatků a
výpisů proto hlásí **Accounts & deposits**; čtení transakcí hlásí
**Financial accounting** a čtení souhlasů hlásí **Open banking**. Lokální orchestrace
návrhů patří do **Channels**; tento label z návrhu nedělá nic spustitelného. Tři nástroje
`markets.*` čtou z product-catalog, jehož datová doména `products` se zobrazuje jako
**Products & pricing**.

Potvrzení platby zasahuje do SEPA i domácích platebních kanálů. Zachovává si nulovou
identitu jediné služby a hlásí **Payments** pouze tehdy, když se oba zdrojoví vlastníci shodují. Chybějící,
neznámí nebo konfliktní vlastníci hlásí **Unclassified**. Kanonická taxonomie je povinný build
resource; image, kterému chybí, je neplatný a nesmí být povýšen.

Oba MCP registry během zpracování resources kopírují tytéž autoritativní vstupy
o vlastnictví. Ekvivalence v CI i při nasazení tyto vstupy zahrnuje, takže změna governance
přebuduje každého čtenáře. Při vyšetřování driftu metadat prohlížejte revidovaný zdroj a zabalené
resources `business-domains/`; nenahrazujte metadata image další ručně psanou mapou domén.
Nasazujte znovu nebo vracejte zpět běžným workflow podepsaných image
a GitOps. Součástí této opravy vlastnictví není žádná databázová migrace, udělení souhlasu, přehrání událostí,
změna schopností ani provedení platby.

## Nástroje markets a klient product-catalog (#16327)

Profil `market-analyst` má tři nástroje jen pro čtení. `markets.list_grants` a
`markets.get_grant` volají `GET /api/v2/passport-grants` a `GET /api/v2/passport-grants/{grantId}`.
`markets.simulate_admission` volá `POST /api/v2/passport-grants/simulate`, protože předává
strukturovanou otázku. Simulace neukládá rozhodnutí, outbox ani auditní záznam. Schválení,
aktivace a odvolání zůstávají zakázané v `tool_tiers.deny` v `agents.yaml`.

V nasazeném prostředí klient používá mTLS s klientským certifikátem a důvěrou v interní CA.
Konfiguraci `product-catalog-authority` jmenuje `MCP_CATALOG_TLS_CONFIGURATION`. Definuje ji
připojený GitOps ConfigMap, aby produkční start testovacího JARu nevyžadoval certifikát.
Lokální běh a testy používají HTTP.

Token klienta `openbank-mcp` potřebuje výchozí scope `catalog:read`. Product-catalog jej mapuje
na `CATALOG_SCOPE_READ` pro kontrolu role a politiky OPA. Grant pokrývá
`catalog.passportGrant.list` a `catalog.passportGrant.read`. Šablony deklarují scope pro nový
import realmu. Stávající realm vyžaduje samostatné nastavení vlastníkem.

Při opakované odpovědi 403 ověřte, že claim `scope` obsahuje `catalog:read`. Při chybě TLS ověřte
připojení klientského certifikátu a volbu TLS konfigurace. Odpověď 401 ukazuje na problém s
přihlašovacím údajem klienta.

## Sanitizace výsledků nástrojů (ADR-0383 D7)

Výsledky staff nástrojů a zákaznická čtení zůstatků a transakcí procházejí přes `McpPiiMasker`
(maskování podle názvu pole a celé hodnoty), `McpToolResultSanitiser` (D7) a nakonec `McpUntrustedData.wrap`.
Například kategorie transakcí používají mezi slovy jedinou mezeru, zatímco číselné částky si
zachovávají svůj JSON typ. Zákaznické vyhledání účtů promítá identifikátory podle grantu k účtu.
Potvrzení návrhů plateb (draft) uchovávají úplné instrukce pro kontrolu a podpis v OpenBank.
Maskování nahradí celé hodnoty polí `sourceBookingContext` a `targetBookingContext` služby
Transaction řetězcem `***` ještě před předáním výsledku nástroje. Tato pole slouží
k odsouhlasení účetnictví. Nástroje MCP vnořené identifikátory ani atributy nedostanou.
Pole `restrictionReason` ve stavu účtu (#18548) projde jen jako uzavřený kód (`ACCOUNT_RESTRICTED`,
`ACCOUNT_RESTRICTION_UNKNOWN`). Jakýkoli volný text v tomto poli se zamaskuje na `***`.
Pole `exchangeLegs` transakce (#19052) předá částku, měnu a směr `DBIT`/`CRDT` obou stran směny
mezi měnovými kapsami. Jakýkoli volný text v poli `direction` se zamaskuje na `***`.
Sanitizér prochází každou řetězcovou hodnotu a každý klíč objektu ve výsledku. Klíč, který sanitizér
musel změnit, je zahozen, pokud jeho vyčištěná podoba pojmenovává jinou položku, takže ji nikdy nemůže zastínit. Nepoužívá seznam
volnotextových názvů polí, takže pole, které přidá nový nástroj, je pokryto bez úpravy zde. Pro každý
řetězec:

- odstraní neviditelné kódové body a zkrátí vstup na 560 zbývajících kódových bodů (4× strop) v jednom
  lineárním průchodu, takže vycpávka nemůže payload dostat přes mez, a každý vzor je lineární;
- aplikuje Unicode normalizaci NFKC;
- odstraní kódové body typu control, format (zero-width, bidi, word joiner, BOM), Unicode tag, private-use a
  oddělovače řádků/odstavců (zalomení řádku se stane mezerou);
- dekóduje procentově kódované ASCII a HTML entity až do pevného bodu (nejvýše 3 kola) a poté
  zopakuje předchozí krok;
- nahradí zástupným symbolem syntaxi markdown obrázků a odkazů, referenční definice, HTML tagy, autolinky, URL
  (schéma, `www.` a protokolově relativní `//host`) a schémata typu `javascript:`/`data:`, a to
  znovu i na textu bez kombinujících znaků, pokud se markup projeví až tam;
- maskuje IBANy uvnitř volného textu (kód země s délkou podle registru ISO 13616, libovolná velikost písmen,
  oddělené mezerou, tečkou, pomlčkou nebo lomítkem) a telefonní čísla (3-3-3 nebo 3-2-2-2, volitelně
  `+CC`/`00CC`, oddělené mezerou, tečkou nebo pomlčkou). Pokud byl vstup zkrácen, maskuje se i koncový
  fragment IBANu. Maskování se vynechá pouze u systémového id pole z allowlistu (`id`, `accountId`,
  `paymentId`, `consentId`, `transactionId`, `statementId`, `proposalId`, `partyId`, `fromAccountId`,
  `debtorAccountId`, `sessionId`), jehož hodnota je UUID, a u pole částky, jehož hodnota je
  prosté desetinné číslo. Pole ovládané plátcem, například `endToEndId`, není nikdy vyňato;
- neutralizuje napodobeniny značek nedůvěryhodných dat, porovnávané na kostře (NFD, odstraněné
  kombinující znaky, case folding, zaměnitelné znaky z cyrilice/řečtiny/arménštiny/čerokí/lisu/malých kapitálek mapované na
  latinku, libovolný úsek nepísmen mezi slovy). Tabulka zaměnitelných znaků je vendorovaná, protože
  ICU4J není na runtime classpath; napodobenina mimo ni je známé reziduum;
- omezí výsledek na 140 znaků (maximum nestrukturované remittance informace SEPA) a zkrácenou
  hodnotu ukončí `…`.

IBANy se kontrolují podle země a délky, nikoli podle kontrolního součtu ISO 7064 mod-97. Reference
věřitele RF projde mod-97 a není účtem, a IBAN s překlepem mod-97 neprojde, a přesto
účet identifikuje. `McpPiiMasker` používá stejnou kontrolu pro celé hodnoty, takže už nemaskuje RF referenci.

Pole `logoUrl` je jediná zachovaná URL. Přežije pouze jako `https` na hostu v
`McpToolResultSanitiser.CDN_HOSTS`, bez query, fragmentu nebo userinfo. Jakákoli jiná hodnota pole
odstraní. Žádný konfigurační přepínač neexistuje.

Red-team sada (`src/test/resources/redteam/`) tyto vlastnosti měří a `known-gaps.json`
uvádí, co je stále otevřené. Dnes je to jediná položka: jméno fyzické osoby uvnitř volného textu, které
nemá žádný tvar, podle kterého by se dalo porovnat.

## Handly účtů pro řetězení nástrojů (#16678)

Výsledky staff nástrojů maskují každý IBAN na jeho poslední čtyři znaky (ADR-0383 D7), takže model nemůže předat
IBAN z `list_accounts` zpět jako `accountId`. Každý objekt výsledku s `iban` proto nese také
`accountRef`: `acr_` následované base64url HMAC-SHA256 bez paddingu nad rozsahem volajícího
(`agentId`, `consentId`, `sid` relace) a IBANem. Ref se připojuje až po proběhnutí maskeru a
sanitizéru, takže nepotřebuje výjimku ze sanitizace, a upstream pole pojmenované `accountRef`
se sanitizuje jako kterékoli jiné (řetězec ve tvaru refu může za `-` nést IBAN).

Volající, jehož token nemá `sid`, nedostane `accountRef` vůbec a každý ref, který předloží, je odmítnut.
Bez relace by rozsahem byl jeden agent pod jedním souhlasem, sdílený všemi jeho relacemi, a proto
služba selže bezpečně, místo aby vydala slabší handle. Takový volající může stále předat celý
IBAN jako `accountId`. Každý zadržený nebo odmítnutý handle inkrementuje
`openbank_mcp_account_ref_unavailable_total{reason="no_session",op="issue"|"resolve"}`, takže volající,
kteří tímto způsobem přijdou o řetězení, jsou viditelní. `issue` počítá pouze výsledky, které nesly účet.

Kteří volající dnes mají id relace: staff OBO cesta jej nastavuje na `jti` vyměněného tokenu,
který je navázán na živý řádek `agent_session` (ADR-0224), takže OBO volající refy dostávají vždy. Žádná šablona realmu
v tomto repozitáři nevydává subjekt `agent:` ani claim `consent_id`, které agentní cesta
vyžaduje, takže žádný agentní token z nich se na tuto cestu zatím nedostane. Kdokoli bude tyto tokeny vydávat, musí také
emitovat `sid`, jinak tito volající spadnou zpět na celé IBANy a výše uvedený čítač to ukáže. `get_balance`, `list_transactions` a
`get_statement` přijímají `accountRef` (preferováno) nebo celý IBAN v `accountId`, ale ne obojí.

Ref se nikdy nedekóduje. Server přečte vlastní `list_accounts` volajícího v rozsahu jeho souhlasu, spočítá
ref každého IBANu pro vlastní rozsah volajícího a porovná je v konstantním čase. Ref od
jiného agenta, souhlasu nebo relace, případně pozměněný ref, neodpovídá ničemu a je odmítnut s JSON-RPC
`-32602` (`accountRef is not valid for this caller`) ještě před voláním čtecího portu. Rozložení refu
stojí jedno čtení `list_accounts` navíc.

Klíčem je `openbank.mcp.account-ref.secret` (env `OPENBANK_MCP_ACCOUNT_REF_SECRET`, z
ExternalSecret `mcp-service-account-ref`, `secretKeyRef` volitelný). Všechny repliky jej musí sdílet a
hodnota se nikdy neloguje. Hodnota, která je nastavena, ale je kratší než 32 bajtů, zabrání startu. Pokud
chybí, služba vygeneruje náhodný klíč pro daný proces, zaloguje jedno WARN a hlásí
`openbank_mcp_account_ref_ephemeral_key` = 1. Refy pak přestanou fungovat přes restart nebo mezi
pody, a ref, který se nerozloží, je odmítnut, takže jedinou cenou je čtení `list_accounts` navíc.

Klíč nikdo neseeduje. ESO generátor `Password` (`mcp-service-account-ref-key`, 48 znaků,
`refreshPolicy: CreatedOnce`) jej vylosuje uvnitř clusteru a je deklarován v sekci `generated:` v
`.github/config-inventory.yaml`. Po první synchronizaci restartujte pody a ověřte, že gauge ukazuje
0; alert `McpAccountRefEphemeralKey` (warning) se spustí, když pod hlásí 1 po dobu 15m. Rotace: smažte Secret `platform/mcp-service-account-ref` (ESO jej znovu vygeneruje) a restartujte
pody; nevyřízené refy jsou pak odmítnuty a model znovu přečte `list_accounts`. Pevnou, netajnou hodnotu nesou pouze profily `%dev` a
`%test`. Rotace klíče zneplatní každý nevyřízený ref
a model se zotaví opětovným voláním `list_accounts`.

## Vrstvy konformních a fuzz testů

Modul nese pro MCP povrch dvě testovací vrstvy (issue #16617). Protokolová
konformita (`McpSpecConformanceTest` v procesu, `McpHttpConformanceIT` přes HTTP) ověřuje
JSON-RPC obálku, `initialize`, `tools/list` a sémantiku chyb nástrojů vůči MCP
specifikaci. Fuzzing (`McpToolCallFuzzTest`, `McpDownstreamFuzzTest` a na úrovni drátu
`McpToolCallWireFuzzIT`) přehrává pevný nepřátelský korpus přes každý argument `tools/call`:
NUL, osamocené surrogaty, megabajtové řetězce, hluboké zanoření, chybné JSON typy, obrovská čísla a
nesmysly ve tvaru IBANu. Invarianty jsou: žádné HTTP 500, žádný stack trace ani interní název třídy,
omezená odpověď a žádné downstream volání pro neplatný vstup.

Heap testovací JVM je v buildu modulu nastaven na 2g, protože korpus posílá těla o 1 MiB a
11 MiB; výchozí heap workeru dojde v HTTP testovacím klientovi. To se týká pouze
spouštění testů, nikoli image služby.

Zpevnění vstupu (zacházení s NUL, zrcadlený vstup, meze argumentů) se sleduje v #16628.

## Revize protokolu: 2025-06-18 a 2026-07-28 (#16629)

Server mluví oběma revizemi. `McpProtocolProfile` drží veškeré odlišné chování, takže
endpoint pouze dispatchuje. Revize požadavku se bere z hlavičky `MCP-Protocol-Version`,
jinak z `params._meta.protocolVersion`, jinak, pouze pro `initialize`, z
vyjednání nad navrženou verzí. Není-li přítomno nic z toho, požadavek se považuje za
2025-06-18. Hlavička jmenující jakoukoli jinou revizi dostane HTTP 400 a nikdy se tiše nedowngraduje.
O 400 se rozhoduje až po autentizaci. Legacy profil není zamrzlý bajt po bajtu: také
získává prázdné `resources/list`, `annotations` nástrojů, `additionalProperties: false` u nástrojů bez parametrů
a chybu parsování -32700 — vše aditivně.

`initialize` zrcadlí podporovaný návrh. Na jakýkoli jiný návrh odpoví nejnovější
podporovanou revizí, která není novější než návrh. Pokud žádná podporovaná revize není tak stará,
nebo návrh není datum, odpoví nejnovější podporovanou revizí.

| Chování | 2025-06-18 (legacy) | 2026-07-28 |
|---|---|---|
| Notifikace | 204 | 202; jakýkoli požadavek bez `id` je notifikace a neodpovídá se na něj |
| Obálka (`jsonrpc`, řetězcová `method`, nenulové `id`) | nevaliduje se | -32600 Invalid Request |
| `ping` | `{"pong":true}` | `{}` |
| Neznámá metoda | HTTP 200 + -32601 | HTTP 404 + -32601 |
| Neznámý nástroj / `tools/call` bez řetězcového `name` | výsledek `isError` | -32602 (o neznámém nástroji se rozhoduje až po rozložení volajícího a auditu, takže neautentizovanému volajícímu neumožní odlišit neznámý nástroj od zamítnutého) |
| Neplatné argumenty nástroje | -32602 | výsledek `isError`, který model může opravit |

Obě revize dostávají: `resources/list` (prázdné, což podkládá inzerovanou schopnost), `annotations`
nástrojů (`readOnlyHint`; `propose_payment` není read-only ani destruktivní),
`additionalProperties: false` u nástrojů bez parametrů, JSON-RPC -32700 v odpovědi 400 pro tělo,
které není JSON, a ochranu `Origin`. Ochrana odmítne požadavek nesoucí `Origin`,
který není uveden v `mcp.http.allowed-origins` (env `MCP_HTTP_ALLOWED_ORIGINS`), s 403. Požadavku
bez `Origin` se to netýká a serverové klienty jej neposílají.

**Ukončení podpory.** 2025-06-18 může být odstraněna po **2027-06-30**
(`McpProtocolProfile.LEGACY_DEPRECATED_AFTER`).
`openbank_mcp_protocol_requests_total{protocol_version}` počítá požadavky podle revize. Tag
je řetězec podporované revize nebo `unsupported`, nikdy hodnota, kterou poslal volající. Legacy
profil odstraňte, až tato řada bude pro `2025-06-18` ukazovat nulu dost dlouho na to, abyste si byli jisti.

Neautentizované chování staff rootu (200 s prázdným seznamem nástrojů) je záměrné.
Výzva 401 podle RFC 9728 a dokument metadat patří zákaznickému rootu (ADR-0383 D1), proto
`McpHttpConformanceIT` ponechává H1/H2 na `/mcp` vypnuté.

## Audience tokenu na /mcp

`/mcp` přijme bearer token pouze tehdy, když jeho claim `aud` obsahuje `openbank-mcp-service` (RFC 8707, ADR-0383 D1, #16622). Token vydaný pro jakýkoli jiný resource, nebo token bez audience, je odmítnut s HTTP 401 a `WWW-Authenticate: Bearer error="invalid_token"` na každé JSON-RPC metodě, ještě před výpisem nebo voláním nástrojů. Odmítnuté `tools/call` je přesto auditováno jako DENIED s důvodem `token audience mismatch` a meter `caller_identity` jej započítá jako selhání rozložení. Volání zcela bez tokenu se nemění: odpovídá se mu bez nástrojů, jako dříve.

Kontrola je v `McpEndpoint` a znovu v `CallerContextResolver`, nikoli v `quarkus.oidc.token.audience`. Toto nastavení platí pro celý tenant a `/api/v1/mcp/sessions` se volá vlastním tokenem operátora, jehož audience není tento server.

Jediným volajícím ve stromu je dnes OBO route admin-ui, která výměnu provádí s `audience=openbank-mcp-service`, a audience tak již nese. Žádný klient realmu zatím nevydává tokeny `agent:`; vydavatel, který s tím začne, musí přidat audience mapper pro `openbank-mcp-service`, jinak jeho tokeny dostanou 401.

Pokud je OIDC vydavatel nedostupný, Quarkus OIDC odmítne předložený token s HTTP 500 místo 401. To je bezpečné selhání (nic se k endpointu nedostane) a zde je ponecháno tak, jak je.

## Algoritmus podpisu tokenu (#17700)

`QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM` fixuje algoritmus, který Quarkus přijímá na výchozím tenantu a na tenantu `customers`. Bez nastavení se token ověří libovolným algoritmem, který podporuje klíč jeho `kid`, takže realm, který stále publikuje svůj RSA klíč, dál přijímá RS256 i poté, co se jeho výchozí algoritmus přesune na ES256. GitOps nastaví `ES256` až poté, co jím podepisují oba realmy.

`customers-hosted` je zafixován také, protože sdílí vydavatele customers a nemá omezení cesty, takže ponechání bez fixace by drželo otevřenou cestu pro RS256. Klienti hostovaní bankou stále dostávají přístupové tokeny RS256, proto je před zapnutím hostovaného OAuth převeďte na EC custody piny a odstraňte jejich per-klientský RS256 pin.

## Audience tokenu zákaznického tenantu (#17835)

Tenanty `customers` a `customers-hosted` nastavují `quarkus.oidc.<tenant>.token.audience: openbank-mcp-service` (RFC 8707). OIDC tenant pak sám odmítne platně podepsaný token z customers realmu, jehož `aud` nejmenuje tuto službu — například běžný zákaznický token `openbank-app`, který nese pouze `aud: openbank-edge`/`openbank-rum` — odpovědí HTTP 401 **dříve**, než doběhne jakákoli logika zákaznické větve nebo politiky. Jde o vlastnost „odmítnuto před voláním politiky“, kterou customer-edge zafixoval v #19056/#19151, aplikovanou na MCP zákaznický kanál.

Je to doplněk na úrovni tenantu ke kontrole audience na úrovni endpointu `/mcp` výše: ta chrání staff/výchozí tenant v `McpEndpoint`/`CallerContextResolver` (nemůže být v `quarkus.oidc.token.audience`, protože `/api/v1/mcp/sessions` používá vlastní token operátora); tato chrání zákaznické tenanty na vrstvě OIDC, kde je každý token na těchto tenantech vydán pro tuto službu.

Změna realmu není potřeba: všech šest aktivních MCP klientů v customers realmu už nese mapper `mcp-service-audience` (#16664); vypnutý read-delegation klient nic nevydává. Baseline brány inbound-audience klesá 69 → 67 (oba MCP tenanty jsou nyní vynucené místo baselinované).

**Podmínka nasazení (krok vlastníka):** ověřte, že ŽIVÝ `openbank-customers` realm skutečně vydává `aud: openbank-mcp-service`, než se tento klíč dostane do podů. Import realmu běží pouze při cold startu Keycloaku (#3246) a CronJob driftu realmu porovnává role, ne mappery — pokud živý mapper chybí, vynucení audience by odmítlo 401 každý pravý zákaznický token. Podle potřeby sjednejte nápravu dle runbooku 0009.

## Allowlist hlavičky Authorization na staff rootu (#16590, #17099)

Na staff rootu `/mcp` je hlavička `Authorization` volitelná, ale pokud je přítomna, musí jít o přesně
**jednu** hlavičku, jejíž celá hodnota je `Bearer <b64token>` (RFC 6750 §2.1). Schéma nerozlišuje velikost písmen,
následuje jediná mezera a `[A-Za-z0-9-._~+/]+=*`, nic jiného. Staff JWT z Keycloaku tomu odpovídají.

| Požadavek | Odpověď |
|---|---|
| Žádná hlavička `Authorization`, nebo jedna platná `Bearer <b64token>` | Běžné zpracování (kontrola audience, poté dispatch) |
| Hodnota začínající schématem `DPoP` (libovolná velikost písmen, libovolné bílé znaky), nebo platný Bearer vydaný realmem customers | 401 `invalid_token`, odkazující klienta na `/customer/mcp` |
| Cokoli jiného: seznamy oddělené čárkou, tabulátory, nadbytečné nebo ne-ASCII mezery, jiná schémata jako `Basic`, prázdný token | 400 `invalid_request` |
| Více než jedna hlavička `Authorization`, nečitelná hlavička nebo žádný injektovaný požadavek | 400 `invalid_request` (bezpečné selhání) |

Kontrola běží před kontrolou audience a před rate limiterem. 400 zde znamená, že klient poslal poškozený
přihlašovací údaj, nikoli že byl token odmítnut.

## Throttling a meze požadavků (ADR-0383)

`McpRateLimiter` běží PŘED rozhodnutím politiky, takže záplava volání, která by byla stejně zamítnuta, nestojí žádný round trip do PDP.

- **Pořadí pro `tools/call`:** rozložit volajícího, čerpat okno rate limitu, vzít slot pro souběžné volání, poté PDP gate a nástroj. Odmítnutí vrací chybu nástroje typu throttled; slot se uvolní na každé výstupní cestě, včetně selhání PDP nebo nástroje.
- **Rozložení volající** jsou klíčováni identitou volajícího: minutové a denní okno (`openbank.mcp.rate-limit.calls-per-minute`, výchozí 60; `calls-per-day`, výchozí 1000) plus strop souběžných volání (`max-in-flight`, výchozí 4).
- **Anonymní volající** (bez rozložitelné identity) sdílejí JEDEN malý bucket (`anonymous-calls-per-minute`, výchozí 10), čerpaný ještě před zápisem jakéhokoli auditního řádku nebo identitního meteru, takže omezena je i neautentizovaná záplava.
- **`tools/list`** prochází stejným limiterem před jakýmkoli voláním PDP (rozložený volající: jeho vlastní okno; jinak anonymní bucket). Odmítnutí je JSON-RPC chyba s kódem -32029.
- **Pozorovatelnost:** každý throttlovaný požadavek inkrementuje `openbank.mcp.throttled{surface,caller}` (a meter volání nástrojů jako DENY), ale auditní stopa dostane nejvýše jeden řádek na volajícího, případně na anonymní bucket, na minutové okno. Během záplavy proto metery záměrně převyšují počet auditních řádků.
- **Strop těla požadavku:** `quarkus.http.limits.max-body-size` (`MCP_MAX_BODY_SIZE`, výchozí 64K) odmítá příliš velká těla s HTTP 413 ještě před parsováním. Platí pro celou službu.
- **Konfigurační klíče** (env override v závorkách): `openbank.mcp.rate-limit.enabled` (`MCP_RATE_LIMIT_ENABLED`), `calls-per-minute` (`MCP_RATE_LIMIT_PER_MINUTE`), `calls-per-day` (`MCP_RATE_LIMIT_PER_DAY`), `anonymous-calls-per-minute` (`MCP_RATE_LIMIT_ANON_PER_MINUTE`), `max-in-flight` (`MCP_RATE_LIMIT_MAX_IN_FLIGHT`).
- **Stav je v procesu** (replicas: 1), takže stropy se násobí počtem replik a resetují se při rollu podu, dokud nepřistane slice se sdíleným úložištěm.

## Allowlist MCP klientů (ADR-0385 D1)

`src/main/resources/mcp-client-allowlist.yaml` je jediná deklarace toho, kteří MCP klienti třetích stran se smějí připojit a v jaké úrovni (tier). Úroveň se přiděluje podle toho, jak se klient registruje, nikdy podle názvu produktu a nikdy z claimu tokenu nebo z metadat dodaných klientem.

- **Tier H (hostovaný):** důvěrný (confidential) klient s pevným HTTPS redirectem a autentizací klienta na token a refresh endpointech. Výchozí je `private_key_jwt`, jehož sada klíčů je commitnuta pod `mcp-clients/` a v deklaraci fixována svým sha256. Keycloak ji dostává inline, takže nikdy klíče nestahuje. Client secret je povolen pouze v rámci zaznamenané výjimky `secret_exception` na nejvýše šest měsíců a po datu `expires` CI selže.
- **Tier L (lokální):** veřejný klient s loopback redirecty (`http://127.0.0.1/…`, `http://[::1]/…`, libovolný port; `localhost` se nepřijímá). Jeho tokeny musí být vázány přes DPoP.

Deklarace aktuálně řídí konfiguraci klientů v realmu customers. `.github/scripts/gen-mcp-realm-clients.py` zapisuje každého klienta do `customers-realm-template.json`. Každý klient dostane PAR, PKCE S256, přesné redirecty, žádný direct, implicit, device ani token-exchange grant, `offline_access` jako jedinou roli, audience `openbank-mcp-service` a ve výchozím stavu prohlížečový flow s čerstvým passkey bez cookies. Revidovaná registrace Tier H může deklarovat `browser_flow: native-passkey` a použít vyhrazený mobilní handoff a flow se zadrženým kódem. Aplikace ověří passkey navázaný na autorizační požadavek a Keycloak zadrží kód, dokud neproběhne samostatné SCA. Gate `mcp-client-realm-parity` ověřuje navázání specifické pro klienta a povinné kroky flow.

Je-li zákaznický kanál zapnutý, tato služba soubor při startu také čte a přijímá podle `azp` vůči němu (viz *Přijetí do zákaznického kanálu* níže). Každý deklarovaný klient zůstává `enabled: false` v souladu s pořadím zpřístupnění podle ADR-0383. Registrace ChatGPT a Claude ve vygenerované šabloně volí nativní flow. Aktivace v existujícím sandbox realmu vyžaduje samostatnou, cílenou runtime rekonciliaci a zpětné přečtení vazeb klienta před zapnutím kterékoli z registrací.

## Přijetí do zákaznického kanálu (ADR-0385)

Zákaznický MCP kanál přijímá pouze tehdy, když je `openbank.mcp.customer.enabled` zapnuté a
klient z allowlistu předloží token ze zákaznického realmu vázaný na DPoP proof. Discovery se řídí
RFC 9728: `GET /.well-known/oauth-protected-resource` a jeho forma s příponou cesty
`/.well-known/oauth-protected-resource/mcp` vracejí metadata resource (vydavatel,
`authorization_servers`, podpisové algoritmy DPoP) sestavená pouze z allowlistu a nakonfigurovaného
vydavatele, nikdy z hlaviček požadavku. Je-li kanál vypnutý, oba endpointy odpovídají 404 —
nic neinzeruje kanál, který nikoho nepřijímá.

`McpEndpoint` dostává spolupracovníky zákaznické větve přes CDI bean
`CustomerChannelDeps`. Balík závislostí poskytuje vyhledání grantu, čtecí nástroje, audit,
metriky, throttling a rozlišení adresy klienta. Endpoint vytvoří zákaznickou větev pouze tehdy,
když kanál dodá politiku přijetí. Přímé testy endpointu nechávají zákaznickou větev vypnutou bez
injektovaných zákaznických závislostí nebo HTTP požadavku. Vyhledání adresy klienta zůstává odložené, dokud
odmítnutí bez subjektu nepotřebuje auditní klíč.

## Zákaznické účty, zůstatky a návrhy plateb (ADR-0383)

Při připojování asistenta v OpenBank si klient vybírá, které účty a oprávnění sdílí.
Hostovaný endpoint pro toto připojení zpřístupňuje nástroje:

| Nástroj | Co klient může udělat | Požadovaný přístup |
| --- | --- | --- |
| `list_accounts` | Najít sdílené účty před kontrolou zůstatku nebo přípravou převodu. Oprávnění k detailům účtu přidává typ účtu a ověřený IBAN/BBAN, jsou-li k dispozici. | Aktivní grant k detailům, nebo aktivní grant k zůstatku pro omezený selektor účtu. |
| `get_balance` | Přečíst zůstatek sdíleného účtu. | Hostovaný OAuth scope `mcp:balance:read`, zapnutá čtení zůstatků a `ACCOUNT_READ_BALANCES` na daném účtu. |
| `propose_payment` | Připravit návrh platby nebo převodu mezi vlastními účty klienta. | Hostovaný OAuth scope `mcp:payment:propose` navíc ke čtecímu scope, zapnuté návrhy a `ACCOUNT_PROPOSE_PAYMENT` na zdrojovém účtu. |

Návrh zůstává čekající, dokud klient nezkontroluje částku a cíl a nepodepíše jej
silným ověřením klienta v aplikaci OpenBank. Udělení přístupu k vytváření návrhů
platbu nepodepisuje. ChatGPT může zobrazit nástroj pro návrhy a nabídnout tak rozšíření scope. Klient
s pouze čtecím připojením musí dodatečný přístup výslovně schválit, než lze návrh vytvořit.
Kontrakt nástrojů na straně banky je sdílený napříč hostovanými asistenty. Přihlášení, discovery nástrojů
a mobilní schvalovací cesta každého hostitele vyžadují samostatné ověření. Cvičení v sandboxu ChatGPT poskytuje
důkaz pouze pro ChatGPT.

### Kontroly grantů na straně banky

- **Klienti vázaní na připojení.** S `mcp.customer.connection-binding.enabled` musí ověřený
  token nést bankou vydané `openbank_mcp_connection_id`. Každé vyhledání grantu zahrnuje toto
  připojení, stranu (party), klienta a klíč proofu. Čtení zůstatku vyžaduje funkci zůstatku vázaného
  na certifikát. Návrhy vyžadují `mcp.customer.connection-binding.propose-enabled` a úložiště
  návrhů kontroluje totéž připojení. Vazbu na připojení zapínejte, pouze když realm claim vydává
  a úložiště grantů ji vynucuje. Legacy profil odmítne token, který nese ID
  připojení. Historie transakcí je mimo profil vázaný na připojení.
- **Legacy přímí zákazničtí klienti.** Relace bez vazby na připojení může navíc nabízet
  `list_transactions` pro `ACCOUNT_READ_TRANSACTIONS`. Její volání zůstatků a transakcí vyměňují
  token klienta za token platný nejvýše 60 sekund s jedinou downstream audience
  a odpovídajícím čtecím scope. Žadatele konfiguruje `mcp.customer.exchange.client-id`
  a `MCP_CUSTOMER_EXCHANGE_CLIENT_SECRET`. Blok `exchange:` v allowlistu klientů
  konfiguruje audience klienty a scopy realmu. Selhání výměny odmítne požadované čtení.
- **Odvolání.** Bankovní služba volá `POST /api/v1/delegations/mcp-client/resolve`
  služby delegation-service při discovery i invokaci. Ponechte
  `mcp.customer.grant-cache-ttl` na výchozím `PT0S`, aby další volání vidělo potvrzené
  odvolání. Downstream 401 nebo 403 zneplatní jakoukoli diagnostickou položku cache.
- **Audit.** Trvalý záznam používá oddělené klíčované reference pro klienta a pro grant.
  Povolené čtení účtu zahrnuje referenci na souhlas daného grantu.

## Valkey zákaznického kanálu (`mcp-valkey`)

Sdílené úložiště ochrany před opakováním DPoP a rozpočtů D5.3 používá StatefulSet se třemi
uzly Valkey. Jeden uzel je primární, dva jsou repliky. Sentinel má kvorum dva a detekuje výpadek
po pěti sekundách. Klient mcp-service po volbě automaticky přejde na primární uzel.

- **Ochrana při změně primárního uzlu.** Atomický zápis porovná `master_replid` s uloženou
  epochou. Při změně uzlu nebo vyprázdnění úložiště založí novou epochu z maxima času Valkey,
  hodin podu a času posledního přijetí. Přičte rezervu
  `mcp.customer.replay-epoch-margin-ms` (výchozí 5 s). Důkaz s
  `iat <= epocha + futureSkew` musí obsahovat nonce aktuální epochy. Jinak server vrátí 401
  `use_dpop_nonce` s hlavičkou `DPoP-Nonce` a klient může požadavek jednou zopakovat.
  `WAIT 1` a `min-replicas-to-write 1` omezují ztrátu zápisů.
- **Hodiny.** Každých 30 sekund se měří odchylka podu od času úložiště
  (`openbank_mcp_customer_replay_clock_offset_seconds`). `MCPReplayClockOffset` hlásí odchylku
  nad 2,5 s. Čas posledního přijetí smí předběhnout čas úložiště nejvýše o nastavenou rezervu.
  `MCPReplayHighWaterAhead` hlásí překročení. Rezerva mimo rozsah 2,5 až 30 s znemožní start.
  `MCPNodeClockDrift` sleduje maximální chybu hodin uzlu nebo nesynchronizovaný čas po 10 min.
  `MCPNodeClockSignalMissing` hlásí chybějící metriku.
- **Projev výpadku.** Volba a přepojení obvykle znamenají 5 až 15 s odpovědí 503. Po nové epoše
  může první požadavek klienta po dobu `futureSkew` (60 s) vyžadovat nonce. Přijatý důkaz se
  znovu nepřijme, pokud hodiny podů a úložiště souhlasí v mezích rezervy.
- **Úložiště je bez perzistence.** Jednotlivý uzel se po restartu znovu synchronizuje. Po ztrátě
  všech uzlů prázdné úložiště zahájí novou epochu a rozpočty D5.3 začnou od nuly.
- **Kapacita a repliky.** `noeviction` při zaplnění odmítne zápis a kanál odpoví 503
  `replay_store_unavailable`. Alerty `MCPValkeyMemoryNearMax` a `MCPValkeyMemoryFull` hlídají
  paměť. `MCPValkeyReplicaDegraded` signalizuje jednu dostupnou repliku.
  `MCPValkeyNoReplica` signalizuje stav, kdy žádná replika nemůže potvrdit zápis.
- **Změny a rotace.** Před rotací odstavte zákaznický kanál přes GitOps a ověřte dokončení
  rolloutu. Při rotaci sdíleného hesla počítejte s vyprázdněním úložiště. Při rotaci HMAC
  klíče se nesmějí překrývat pody se starou a novou verzí. Nová verze mění epochu a dříve
  vydané nonce už neprojdou ověřením. Provozní postupy jsou v [anglické dokumentaci](https://github.com/JiRaska/open-bank-oss/blob/main/openbank-mcp-service/src/main/resources/docs/05-operations.en.md#customer-channel-valkey-mcp-valkey).

### McpCustomerReplayStoreDown

Každá MCP replika používající sdílený Valkey každých 30 sekund kontroluje, že její klient pro přijetí
dokáže zapsat expirující probe klíč. Gauge `openbank_mcp_customer_replay_store_up` je 1 při
potvrzení a 0 při timeoutu nebo odmítnutí. První vzorek je neznámý, dokud probe
nedoběhne. Repliky používající úložiště v paměti nebo s vypnutým zákaznickým kanálem gauge vynechávají.

Replika hlásící 0 po dobu dvou minut spustí kritický alert i v období nečinnosti.
Zkontrolujte z dotčené repliky paměť, konektivitu a autentizaci Valkey. Po opravě
ověřte, že replika hlásí 1. Probe funguje nezávisle na readiness podu.

## Edge hop: mTLS identita, nikoli IP (#16847)

Edge je důvěryhodný podle IDENTITY svého klientského certifikátu, nikdy podle zdrojové IP. Žádný
přepínač `quarkus.http.proxy.*` ani seznam důvěryhodných proxy se nikdy nenastavuje; `ProxyForwardingGuard`
(`@Startup`) s kterýmkoli z nich odmítne nastartovat, takže žádný listener nepřepisuje schéma, host ani adresu
z hlavičky protistrany.

- **Listenery.** `:8443` je TLS 1.3 s VYŽADOVANOU autentizací klienta (`%prod` build-time
  `quarkus.http.ssl.client-auth=required`, certifikát z `mcp-service-internal-tls`); `:8150`
  zůstává prosté HTTP pro volající uvnitř clusteru a proby. Zákaznický root `/customer/mcp` (pouze DPoP,
  tenant `customers`) a jeho metadata podle RFC 9728 se servírují POUZE na `:8443`; na `:8150` odpovídají
  404. Staff `/mcp` ponechává Bearer na obou listenerech.
- **Zákaznické přihlašovací údaje na staff rootu.** `/mcp` odpovídá 401 (`WWW-Authenticate: Bearer
  error="invalid_token"`, popis jmenující `/customer/mcp`) na jakýkoli token z realmu customers nebo jakýkoli
  přihlašovací údaj `Authorization: DPoP`, bez ohledu na stav kanálu, ještě před kontrolou audience a
  limiterem. Počítá se jako `openbank_mcp_customer_rejected_total{layer="token"}` s
  `reason="customer_channel_off"` (kanál vypnutý) nebo `reason="customer_root_required"` (kanál zapnutý);
  odmítnuté `tools/call` se audituje jako DENIED v rámci sdíleného anonymního rozpočtu (nad jeho rámec jednou za
  okno). Více než jedna hlavička `Authorization` na `/mcp` vrací 400 `invalid_request`. Stálá míra `customer_root_required` znamená, že klient
  je nakonfigurován se staff URL.
- **DPoP `htu`.** quarkus-oidc porovnává `htu` proofu s `absoluteURI()`. Na `:8443`, kdy edge
  propouští externí Host, je to `https://<published host>/customer/mcp`, takže není potřeba žádné
  přeposílání; proof pro jiný host, schéma nebo cestu dostane na tenantu 401.
- **Auditní klíč.** `ClientAddressResolver` respektuje JEDINOU hlavičku nastavenou edgem a pojmenovanou
  `MCP_EDGE_CLIENT_ADDRESS_HEADER` (např. `X-Envoy-External-Address`) pouze přes TLS, z ověřeného
  koncového certifikátu, jehož DNS SAN se rovná `MCP_EDGE_GATEWAY_IDENTITY` (CN se nikdy nekonzultuje), a pouze když se
  vyskytuje jednou jako jediný IP literál. Každá jiná protistrana a prosté HTTP se klíčuje podle surové TCP protistrany;
  `X-Forwarded-For` se nikdy nečte. `ClientAddressKey` je HMAC-SHA256 (náhodný klíč pro každý start) z
  IPv4 /32 nebo IPv6 prefixu /64 (`IpLiteral`, bez DNS); cokoli jiného se klíčuje jako `ip:unknown`.
  Počet různých klíčů bez subjektu je omezen na 4096 za minutu, poté sdílejí `ip:overflow`. Strop je
  odstupňovaný, protože jedna strana může levně držet mnoho sítí: jedna alokace (IPv6 /48, IPv4 /24) smí
  držet 64 různých klíčů za minutu, poté její další sítě sdílejí jeden alokační klíč `net:`;
  jeden region (IPv6 /32) smí držet 256 klíčů včetně alokačních, poté sdílejí
  jeden klíč `region:`. První přetečení v každé minutě zaloguje WARN. Ochrana odmítne
  hlavičku bez SAN pinu nebo bez povinné autentizace klienta.
- **Pouze kanonické cesty.** `McpPathCanonicalFilter` odmítá nekanonické cesty před autentizací na
  obou listenerech, aby HTTP oprávnění, OIDC `tenant-paths` i JAX-RS viděly stejný zápis.
- **Vydávání certifikátů.** Pro identitu `MCP_EDGE_GATEWAY_IDENTITY` musí certifikáty vydávat jen
  oprávněná gateway. Ověřená hlavička se používá pro audit a omezení provozu bez subjektu.
- **Směrování zákaznického kanálu.** GitOps deklaruje `HTTPRoute` v komponentě
  `mcp-customer-route` s backendem na portu 8443. Při změnách směrování ověřte
  `BackendTLSPolicy` (důvěryhodnou CA a DNS SAN cílové služby), nastavení
  `MCP_EDGE_CLIENT_ADDRESS_HEADER` a `MCP_EDGE_GATEWAY_IDENTITY` i omezení přístupu na 8443
  v `NetworkPolicy`. Aktivní stav route ověřte v cílovém prostředí.
- **Symptomy:** pokud každé zákaznické volání dostane na tenantu 401 `invalid_dpop_proof`, edge
  nepropustil externí Host (nebo routoval na `:8150`); pokud všichni volající bez tokenu sdílejí jeden auditní
  klíč, SAN pin neodpovídá certifikátu gateway.

## Zákaznické návrhy plateb (ADR-0383 D6)

Zákaznický MCP kanál nabízí `propose_payment`, když aktivní grant k účtu zahrnuje
`ACCOUNT_PROPOSE_PAYMENT`. Požadavek jmenuje účet plátce a dodává příjemce,
částku, měnu a stabilní `clientRequestId`. Vyžaduje se ověřená relace se zákaznickým tokenem.
Opakujte stejnou instrukci se stejným ID požadavku ve stejné relaci, aby se znovu použil její deduplikační klíč.

Úspěšné volání vrací ID návrhu ve stavu `PENDING`. Klient platbu zkontroluje a autorizuje
pomocí SCA vázaného na transakci v bankovní aplikaci. MCP služba může vytvořit návrh a nemá
žádnou cestu k jeho schválení nebo provedení.

Na aktivním hostovaném připojení s oprávněním k návrhům přijímá `get_payment_proposal_status`
totéž `proposalId` a vrací stav návrhu v bance a jeho expiraci. U čekajícího návrhu
může klient otevřít Návrhy plateb od asistentů v OpenBank nezávisle na doručení
push notifikace. `EXECUTED` zaznamenává provedení na návrhu a nepotvrzuje vypořádání.

Zamítnutí grantu nebo nedostupný účet vede k chybě nástroje bez vytvoření návrhu.
Při výpadku úložiště prošetřete create route služby delegation-service a její rozhodnutí politiky.
Spárujte omezený čítač volání nástroje `propose_payment` a tag zákaznického kanálu s auditním
rozhodnutím MCP. Argumenty a přihlašovací údaje klientů nedávejte do diagnostických logů.

## Metriky a alerty zákaznického kanálu (ADR-0384 slice 1)

Požadavky, identita volajícího, discovery, volání nástrojů a latence sdílejí labely `channel`, `client` a
`synthetic`. Přijatá zákaznická volání používají nakonfigurované krátké ID klienta a syntetickou klasifikaci
důvěryhodného filtru požadavků. Před přijetím zákaznická route zaznamenává
`client="unlisted"`. Staff požadavky nesou `client="none"` a `synthetic="false"`; rozložený
operátor má `channel="operator"`. Staff protokolové požadavky, které nepotřebují rozložení volajícího, používají
`channel="agent"`. Agregace využívá rozložení, které je pro požadavek potřeba tak jako tak.

Pro zákaznické `tools/list` rozlišuje `openbank_mcp_tools_list_total` neprázdný výsledek
(`ok`), dokončené vyhledání bez povolených nástrojů (`grant_denied`) a nedostupné
vyhledání grantu (`grant_unavailable`). Odmítnutí při přijetí se objevují jako `anonymous_denied`,
`throttled` nebo `admission_unavailable`. Klient nadále dostává svou stávající
bezpečně selhávající odpověď. Admin UI čte MCP metriky přes pohled delegations na MCP kanál.
Prahy definují alertovací pravidla flotily.

### Proč volání nástroje selhalo: `openbank_mcp_tool_call_failures_total`

Čítač volání nástrojů zaznamenává `result="FAILURE"` bez důvodu, takže chybné argumenty klienta
a downstream chyba tam vypadají stejně. Každé neúspěšné `tools/call` (a výpadek PDP,
`decision=UNAVAILABLE`) proto také inkrementuje `openbank_mcp_tool_call_failures_total{tool,kind}`,
kde `kind` je uzavřená množina: `invalid_params` (chyba klienta), `unavailable` (inzerovaný nástroj,
za kterým zatím nic není) a `error` (chyba na straně serveru, rovněž výchozí hodnota pro jakýkoli nenamapovaný
důvod a to, na co se mapuje výpadek PDP). Zákaznická čtecí SLO používají vlastní rozhodnutí zákaznického dispatcheru.
Každý čtecí nástroj má oddělené řady pro skutečný a syntetický provoz podle klasifikace důvěryhodného
filtru požadavků. Dostupnost měří dokončená rozhodnutí `ALLOW` a `UNAVAILABLE`, včetně
nedostupného vyhledání grantu. Zamítnutí politikou tento rozpočet nespotřebovává. 30denní cíle
jsou 99,9% dostupnost a 95 % pozorovaných čtení v rámci histogramového bucketu 1,073741824 sekundy.
Najdete je pod `openbank-mcp-customer-availability` a `openbank-mcp-customer-latency` v
Pyrra. Bez pozorování pro daný nástroj a třídu provozu zatím neexistuje žádný naměřený výsledek.
Samotné přihlášení klienta přes front-channel syntetický marker neautentizuje. Před reportováním výsledků canary
ověřte důvěryhodný původ fixture a pozorování `synthetic="true"`.

### Delegace zůstatku klienta vázaná na certifikát

Je-li `MCP_BOUND_BALANCE_ENABLED` true, zákaznický nástroj pro zůstatek odešle původní ověřený
DPoP proof a subject token na `MCP_BOUND_ISSUER_URL`. Ověří, že vrácený token je pro
požadovaný účet a grant, a poté zavolá vyhrazenou route zůstatku na `MCP_BOUND_BALANCE_URL`.
Oba endpointy musí používat HTTPS a sdílet pojmenovanou klientskou TLS konfiguraci vybranou přes
`MCP_BOUND_TLS_CONFIGURATION`. Čtečka zůstatku odmítne neúspěšnou vázanou delegaci.

Resource vydá výzvu `DPoP-Nonce` po validaci podepsaného proofu, když jeho nonce
chybí nebo vypršel. Klient to zopakuje s čerstvým proofem podepsaným stejným DPoP klíčem.
Resource a Keycloak musí sdílet base64url kódovaný `MCP_READ_NONCE_KEY`. Výzva váže
přesný resource a klíč proofu a vyprší po 60 sekundách. Ochrana proti replay proofů zůstává
na nonce nezávislá.

## Privátní zákaznický MCP sandbox

Syntetický sandbox používá privátní HTTPS route s vlastní důvěrou, kanonického zákaznického
vydavatele a hop zůstatku vázaný na certifikát. Smoke testem pomocí prohlížečového runneru ověřte
schválení připojení, čtení zůstatku v rámci scope a odvolání. Kontrolu čekajícího návrhu spouštějte
odděleně s platnými syntetickými účty a se zavedenou hranicí vypořádání.

### Přihlašovací údaje hostovaných zákaznických klientů

Zákaznický MCP endpoint přijímá bearer tokeny pro zapnuté klienty Tier H s podepsaným claimem připojení. Lokální klienti stále potřebují DPoP. Hostovaná čtení zůstatku vyžadují bankovního čtecího vydavatele a jeho vyhrazenou mTLS identitu. Vydavatel zkontroluje původní přístupový token a od Delegation získá povolení v rozsahu účtu, než vydá čtecí token vázaný na certifikát.

`bankSigningKeys` v secretu `mcp-hosted-oauth-site` fixuje klíče realmu customers podle `kid` jako DER SubjectPublicKeyInfo. Přijímají se piny RSA (alespoň 2048 bitů) i EC P-256 a každý pin fixuje svůj algoritmus: RSA ověřuje pouze RS256, EC ověřuje pouze ES256. Během rolloveru klíčů realmu ponechte oba kidy a poté starý odstraňte (#17700).

### Registrace hostovaného klienta ChatGPT

Allowlist deklaruje přesné publikované OAuth client ID a callback ChatGPT. Vygenerovaný klient realmu fixuje revidovanou sadu klíčů RS256 a používá autentizaci private-key JWT. Deklarace zůstává vypnutá, dokud nasazení do sandboxu neověří hostovaný autorizační a refresh flow. Před aktualizací pinu porovnejte rotaci klíčů s publikovaným JWKS dodavatele.

Samostatná sandboxová registrace Claude v realmu customers byla odstraněna, když 24. 12. 2026 skončila její 30denní výjimka. Claude používá registraci vlastněnou bankou `mcp-bank-hosted-claude`, která se autentizuje pomocí `private_key_jwt`. V realmu, kde odstraněný klient `mcp-claude-sandbox` ještě existuje, odvolejte jeho rodiny tokenů a klienta smažte.

### Hostovaný OAuth adaptér

Adaptér obsluhuje `/customer/hosted-mcp` a publikuje vlastní metadata autorizačního serveru. Pro registrovaného klienta zahájí bankovní
PAR transakci a vrací se přes stávající nativní schvalovací flow.
Vydaná relace zpřístupňuje výpis účtů a čtení zůstatků. Bankovní token zůstává v šifrované
úschově podložené OpenBao a volání zůstatku používá stávající hranici autorizace klienta.
Adaptér nezávisle ověřuje přístupový token RS256 vůči schváleným veřejným klíčům.
Online refresh přihlašovací údaj vlastní Keycloak a validuje jej při refreshi. Adaptér jej ukládá
jako neprůhledný v šifrované úschově a jeho expiraci přebírá z autentizované odpovědi s tokenem.

Volání adaptéru na bankovní MCP resource připojí handlery těla odpovědi dříve, než
zapíše požadavek. Rychlý resource by jinak mohl dokončit celou odpověď dříve, než jsou tyto handlery
zaregistrovány, a adaptér by pak selhal s interní chybou místo namapovaného gateway
statusu. Týká se to hlavně retry s `DPoP-Nonce` a prázdných odpovědí.

Hostovaný OAuth startuje vypnutý. Pro aktivaci ve sdíleném sandboxu nakonfigurujte zákaznický kanál,
jeho sdílené replay úložiště a schválený promítaný soubor site. Soubor site volí explicitní piny veřejných
klíčů a odkazuje na CA OpenBao, token service accountu, vyhrazený klientský TLS pár pro banku,
bankovní TLS CA a případné tajemství důvěrného klienta. Tyto reference připojte pouze pro čtení přes
konfiguraci site. Bankou vlastněné identity zaregistrujte dříve, než zapnete odpovídajícího hostovaného
dodavatele. Před testováním konektoru ověřte v discovery vydavatele a token endpoint.

Secret spravovaný site dodává selektor `vendors` a `site.json`. Deploymenty promítají
token service accountu do `/mnt/mcp-hosted-oauth-identity/token` a klíčový pár klienta adaptéru
pod `/mnt/mcp-hosted-oauth-client`. JSON popisuje tyto absolutní cesty a
soubory schválené CA a veřejných klíčů. Selektor `vendors` přijímá `disabled`, `chatgpt`, `claude`
nebo `chatgpt,claude`. Selektor měňte přes GitOps a pod restartujte, aby převzal novou
konfiguraci.

Před zapnutím skutečné autorizace ověřte access logy gateway se syntetickým markerem v query.
Aplikační události hlásí dodavatele a odvozenou korelační hodnotu pro fáze PAR a callback.
Hostovaný MCP inzeruje pouze nástroje. Požadavky na neimplementované metody vracejí JSON-RPC
`Method not found` po přijetí grantu. Volání nástrojů mimo scope vracejí HTTP 403.
Aplikace zaznamená pevnou kategorii odmítnutí a vynechá ID požadavků, metody a argumenty.
Ověřte, že ChatGPT i Claude dokážou zobrazit bankovní schválení, vrátit se do původní relace,
vypsat testovací účet, přečíst jeho známý zůstatek po obnovení tokenu a ztratit přístup po odvolání.
Pro rollback hostovaný OAuth vypněte a hostované testovací granty odvolejte přes podporovaný
flow správy připojení.

Pro privátní registraci ChatGPT MCP přidejte volitelný soubor `chatgpt-scoped.json` vedle
`site.json` v promítaném Secretu. Obsahuje `clientId`, `callback`, `jwksBase64` a `jwksSha256`. Použijte
přesný HTTPS identifikátor klienta a jediný callback ze schváleného dokumentu metadat klienta.
Přesné revidované bajty JWKS z dokumentu zakódujte jako base64 a zafixujte jejich SHA-256.
Při startu se promítaný soubor načte a ověří se digest. Obecná registrace ChatGPT si zachovává
původního klienta a konfiguraci klíčů.

Před rollbackem na starší release odstraňte scoped registraci v site. Aditivní
databázové pole `scoped_client_id` zůstává na místě. Tokeny vydané pro scoped klienta používají
oddělený formát, který starší runtime odmítá. Znovu zapněte tutéž registraci, abyste zachovali její
nevypršené relace, nebo před změnou registrace odvolejte příslušná připojení.


### Výběr účtu pouze pro zůstatek

U vázaného připojení s oprávněním k zůstatku vrací `list_accounts` schválená ID účtů, která
`get_balance` přijímá. Grant pouze pro zůstatek zpřístupní jen toto ID a dostupný nástroj pro zůstatek.
Výpis nečte detaily účtu ani nežádá o downstream token. PDP autorizuje selektor zůstatku
odděleně od výpisu detailů účtu. Každé čtení zůstatku stále vyžaduje vlastní aktivní grant.

### Scope hostovaných návrhů

Hostovaná fasáda je ve výchozím stavu pouze pro zůstatky. Funkce návrhů může inzerovat
`mcp:payment:propose` pouze tehdy, když je výslovně zapnutá a bankou vlastnění klienti podporují
odpovídající volitelný scope. Discovery chráněného resource a úvodní HTTP OAuth výzva inzerují oba
scopy, když jsou návrhy zapnuté. Když jsou návrhy vypnuté, výzva inzeruje pouze scope pro zůstatek.
Token pouze pro čtení,
který se pokusí o návrh, dostane výzvu insufficient-scope. Zapnutí vyžaduje
mobilní souhlasovou cestu a interní kontroly úložiště návrhů. Vnější autorizace musí nový scope výslovně vyžádat a
aktivovaný bankovní grant již musí povolovat návrhy na vybraném účtu. Stávající
rodiny si ponechávají pouze oprávnění k zůstatku. Refresh nikdy nepřidává scope. Fasáda nikdy
nezpřístupňuje schválení ani provedení.

Keycloak také vyžaduje, aby bankou vlastněný klient ChatGPT volitelný scope návrhů výslovně povolil.
Stávající realmy dostávají tuto změnu pro konkrétního klienta přes administraci Keycloaku. Postupujte podle
provozní příručky Keycloaku, aby si klient zachoval stávající autentizační a mobilní souhlasové kontroly.

Vytvoření návrhu používá oddělenou route úložiště pouze pro stroje, klíčovanou přesným aktivním bankovním připojením.
Schválení výsledného návrhu vyžaduje podpis klienta v bankovní aplikaci.

Když ChatGPT do volání hostovaného návrhu zahrne pole pro výběr konektoru (`link_id`),
fasáda jej před přeposláním zahodí. Bankovní připojení a scope určuje přístupový token.
Kontrakt bankovních návrhů nadále validuje všechny obchodní argumenty.

Pro přípravu převodu mezi vlastními účty klienta předejte ID zdrojového a cílového účtu vrácená vyhledáním účtů. Nástroj pro návrhy vrací čekající návrh. Klient jej zkontroluje a podepíše v OpenBank.

Vyhledání účtů vrací typ účtu v bance pouze pro účty, které klient sdílel s oprávněním k detailům účtu. Sdílení pouze pro zůstatek stále vrací selektor a povolený nástroj pro zůstatek. Ověřený IBAN a jeho BBAN jsou zahrnuty pouze ve vyhledání účtů na základě téhož výslovného souhlasu.

### Trvalý audit volání MCP nástrojů

Pro každé auditované volání nástroje nebo požadavek discovery MCP commitne hashově zřetězenou událost dříve,
než vrátí odpověď. Jediná transakce posune hlavu producenta a zařadí událost do fronty. Dokud je Kafka
nedostupná, uspořádaný relay drží čekající hlavu a opakuje pokusy s backoffem. Gauge
`openbank_outbox_oldest_age_seconds{service="mcp"}` sleduje její stáří. Centrální auditní
konzument deduplikuje opakované doručení podle ID události. Zdrojový relay vyžaduje vlastní Kafka mTLS
identitu s právy write a describe na existující AI auditní topic.

Při prvním nasazení vyrolujte `OPENBANK_OUTBOX_DISPATCH_ENABLED=false` na každý MCP pod
dříve, než aplikujete Flyway V9. Během rolloutu aplikace nechte doručování pozastavené. Jakmile je každý pod
ready na V9, zkontrolujte hlavu řetězce, outbox, claim indexy a Kafka přihlašovací údaje. Doručování zapněte
přes GitOps a ověřte, že nový auditovaný požadavek dorazí do centrálního auditu se stejným ID události
a hashem řetězce. Pozastavení zastaví doručování, zatímco zapisovač dál commituje záznamy.

Obálka identifikuje nástroj, rozhodnutí a výsledek. Reference na aktéra, delegaci a relaci
používají klíčovaný digest v doméně specifické pro audit. Discovery může obsahovat počty. Argumenty nástrojů,
výsledky, identifikátory zařízení nebo sítě a volnotextové důvody odmítnutí jsou vyloučeny. Nakonfigurujte
sdílený klíč referencí účtů pro stabilní pseudonymy napříč replikami a restarty. Ověřený
syntetický požadavek nese svou klasifikaci z řádku outboxu až do Kafka hlavičky. Pro syntetické i běžné
požadavky platí stejné auditní kontroly a stejná cesta doručení.

### Nezávislý souhlas se zůstatkem pro hostované klienty

Volitelný životní cyklus pouze pro zůstatek zaznamená při aktivaci po mobilním SCA jedinou
90denní lhůtu. Používá oddělený refresh grant pouze pro banku a nezávisí na
běžné zákaznické relaci. Připojení i refresh ověřují tutéž podepsanou bankovní identitu,
připojení, klíč proofu a lhůtu. Odvolání v OpenBank okamžitě ukončí přístup.

Přepínače MCP, Delegation a Keycloaku nechte vypnuté, dokud nebudou ověřeny kompatibilní služby a
mobilní souhlasové sdělení. Stávající připojení si ponechávají životnost,
se kterou byla vydána. K získání nezávislé životnosti je potřeba nové mobilní
schválení. Pro rollback odvolejte nezávislé rodiny grantů přes stávající
cestu odvolání připojení dříve, než obnovíte starší kód služby.

## Správa schématu

Hibernate schéma nikdy nespravuje: `quarkus.hibernate-orm.schema-management.strategy` je `none` a každou změnu DDL vlastní Flyway. Klíč nahrazuje `database.generation`, který Quarkus 4 odstraňuje (#17914).

## Nastavení exportu telemetrie

Protokol OTLP exporteru (`grpc`) a sampler traců jsou v `application.yaml` zafixovány na hodnoty, se kterými tato služba běžela před fixací, aby je výchozí změny Quarkusu 4 (http/protobuf, 10% sampler) nemohly tiše změnit (#17914). Samotný poměr sampleru se sleduje v #17923.


## Odmítnutí kvůli platebnímu mandátu (ADR-0400)

Při `422 PROPOSAL_MANDATE_REFUSED` vrátí nástroj jednu pevnou větu pro známý důvod
(`PER_PAYMENT_LIMIT`, `PERIOD_LIMIT`, `CURRENCY_NOT_ALLOWED`, `PAYEE_NOT_ALLOWED`, `MANDATE_EXPIRED`,
`MANDATE_REQUIRED`). Neznámé důvody dostanou obecnou větu. Model nedostane částky, čerpání limitu
ani příjemce. Oprávnění zůstává v cache, protože odmítnutí platí pro tuto platbu.
`503 MANDATE_CHECK_UNAVAILABLE` vyzve k pozdějšímu opakování. Ostatní 5xx jsou chyby transportu.

## Inzerované schopnosti a vývojový režim

`initialize` inzeruje `tools` (`tools/list`, `tools/call`) a `resources`, kde `resources/list`
vrací prázdný seznam. `McpSpecConformanceTest` ověřuje soulad inzerovaných a skutečně obsloužených
schopností. Hostovaná cesta pro dodavatele omezuje handshake na `tools`.

Úloha `stageBusinessDomains` kopíruje data do generovaného kořene resources. Kořen repozitáře
není vstupem `processResources`, aby Quarkus ve vývojovém režimu nekopíroval celý repozitář
včetně svého výstupu. `verifyQuarkusResourceRoots` v rámci `check` ověřuje umístění těchto kořenů.

## Ověření relace pracovníka v Admin UI

Před zapnutím konzole nasaďte službu s kontraktem OpenAPI 1.7.
Při načtení katalogu, přípravě návrhu, kontrole podkladů a potvrzení operace
volá konzole `GET /api/v1/mcp/sessions/current` s vyměněným tokenem pracovníka.
Úspěšná odpověď obsahuje identifikátor vázané relace, klienta a účinné role.
Konzole porovná identifikátor s relací z výměny a použije průnik vrácených
rolí s rolemi přihlášeného uživatele.

Při odmítnutí ověřte profil pracovníka, klienta výměny, platnost relace
a omezení rolí. Chybějící nebo nedostupný koncový bod operaci zastaví.
Odvoláním relace odeberete přístup k dalším operacím. Odpověď neukládejte
do mezipaměti a přihlašovací údaje nepište do logů. Oprávnění pracovníka,
nezávislost schvalovatele a ověření konkrétní transakce kontroluje příslušná
doménová služba.

### Oprávnění konzole pro katalog a penzijní produkty

Konzole zaměstnance může požádat o konkrétní oprávnění pro katalog
a schvalování penzijních produktů. Vydání relace i aktuální výměna musí
doložit příslušný rozsah oprávnění. Penzijní rozhodnutí navíc vyžaduje
odpovídající funkci a silné ověření člověka. Při chybějícím formuláři
porovnejte oprávnění obou kroků s omezením klienta. Tokeny do logu nepatří.
Při chybějícím oprávnění konzole akci skryje. Doménová služba ověří
pracovníka znovu. Rozšíření se týká pouze pohledu na relaci konzole.
