# Provoz

## Build & běh

```bash
# Build (lokálně)
./gradlew :openbank-product-catalog:quarkusBuild

# Dev režim (live reload)
./gradlew :openbank-product-catalog:quarkusDev

# Lokální brána před PR
./gradlew detekt ktlintCheck koverVerify build
```

### Kontejnerový image

`:openbank-product-catalog:quarkusBuild` (fast-jar) běží na hostu z **plného kořenového kontextu repa** (kořenový `settings.gradle.kts` `include`uje každý modul) a `.github/workflows/Dockerfile.deploy` zkopíruje výsledný `quarkus-app/` do image `openbank-golden-runtime` (Temurin 25 jlink + CDS na distroless/cc, glibc, #3354; ADR-0410). Běží pod non-root uživatelem `openbank` (uid 100 / gid 101), `EXPOSE`uje 8104 a startuje se ZGC. `openbank-product-catalog/Dockerfile` nic nestaví (#3016) — pipeline z něj čte jedinou věc, řádek `EXPOSE`.

> Platformní pravidlo: **vždy fast-jar, nikdy uber-jar** — Dockerfile.deploy kopíruje `quarkus-app/` na golden runtime. Builduj na hostiteli, ne in-Docker Gradle. Generický helper: `openbank-infra/scripts/build-push-service.sh openbank-product-catalog`.

### Native build a smoke test (#19349)

Samostatný Mandrel native build používá `Dockerfile.native` a kompatibilní UBI 9 runtime. Native executable obsahuje `catalog-packs/**`, `legal-packs/**` a `catalog-seeds/**`, včetně výchozích i sandboxových definic vkladů a penzijních nabídek čtených z classpath. Chybějící či neplatná nakonfigurovaná definice stále zabrání startu služby. `ProductReflectionRegistration` registruje pro Jackson v native režimu sdílené informace o službě, chybovou obálku a payload zahřátí při startu.

Native smoke workflow spustí službu nad dočasným PostgreSQL a kontroluje readiness na portu 8085. Ověřuje též HTTP 200 s metadaty služby na `/api/v1/info`, HTTP 404 se strukturovanou obálkou `NOT_FOUND` na neexistující warm-up cestě, úspěšné JSON round-tripy a reaktivní dotaz `select 1` i pozastavení scheduleru při graceful shutdownu. OPA v tomto testu neběží, proto test nedokládá stav nasazené autorizace. Standardní nasazení nadále používá JVM fast-jar.

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/products/...` | 8104 | REST API produktového masteru |
| `/api/v1/fees` | 8104 | celobankovní sazebník |
| `/api/v2/product-types/...` | 8104 | důvěryhodná schémata a jejich validace |
| `/api/v2/specifications`, `/offerings` | 8104 | generický produktový master a nabídky |
| `/api/v2/offerings/{id}/revisions...` | 8104 | autorský a maker-checker publikační tok |
| `/api/v2/products/{id}` | 8104 | pouze publikované kontextové čtení |
| `/api/v2/events` | 8104 | trvalý kurzor změn pro standalone integrace |
| `/api/v1/info` | 8104 | `ServiceInfoResource` (build metadata, z openbank-libs) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/api/docs` | 8085 | Swagger UI |
| `/q/health` | 8085 | SmallRye Health (liveness + readiness, management port) |

## Konfigurace

Služba se konfiguruje přes `application.yaml`. Bankovní profil vyžaduje PostgreSQL a OIDC; Kafka ani Redis dnes zapojené nejsou:

| Nastavení | Hodnota | Účel |
|---|---|---|
| `quarkus.http.port` | `8104` | port aplikace |
| `quarkus.management.port` | `8085` | port health a metrik |
| `openbank.api.version` | `2` | nejnovější major; response hlavička zohledňuje cestu v1/v2 |
| `REACTIVE_URL` / `JDBC_URL` | lokální PostgreSQL defaulty | databázová URL aplikace a Flyway |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` | lokální vývojové defaulty | databázové přihlašovací údaje |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | lokální OpenBank realm | OIDC issuer/discovery URL |
| `CATALOG_SCOPE_CLAIM` | `scope` | JWT claim se scopes |
| `CATALOG_READ_SCOPE` / `CATALOG_AUTHOR_SCOPE` / `CATALOG_PUBLISH_SCOPE` | `catalog:*` | provider-neutral mapování oprávnění |
| `OPENBANK_CATALOG_PACKS` | bank: `banking,insurance,retirement`; standalone: prázdné | explicitní výběr důvěryhodných packů |
| `OPENBANK_CATALOG_HOME_COUNTRY` (`openbank.catalog.home-country`) | `CZ` | domovská země licencované entity (ISO 3166-1 alpha-2) ukládaná na každý pasportový grant; služba nenastartuje, pokud nejde o dvě velká písmena (ADR-0394 D3) |
| `CATALOG_PENSION_LEGAL_SCOPE` / `CATALOG_PENSION_PRODUCT_SCOPE` | `pension:legal-approve` / `pension:product-approve` | scope, který spolu s realm rolí uděluje schvalovací autoritu (`openbank.catalog.approval.authorities.*`) |
| `OPENBANK_BANK_V1_COMPATIBILITY_ENABLED` | bank: `true`; standalone: `false` | zapnutí legacy bankovního API, seedů a projekce |
| `quarkus.http.cors.origins` | `localhost:3000`, `openbank-admin-ui:3000` | CORS allowlist |
| `quarkus.http.header.*` | bezpečnostní hlavičky | CSP, HSTS, X-Frame-Options, nosniff atd. |
| `quarkus.log.level` | `INFO` | úroveň logů |
| `quarkus.smallrye-openapi.path` | `/q/openapi` | OpenAPI endpoint |
| `quarkus.swagger-ui.path` | `/api/docs` | Swagger UI |

Produkční databázové přihlašovací údaje jsou secrety a musí je dodat deployment; hodnota v repozitáři je jen lokální vývojový default.
Standalone při startu odmítá plaintext OIDC issuer. Legacy `/api/v1` navíc vyžaduje banking pack i
explicitně zapnutý compatibility flag.

### Autentizace produkčních listenerů

V produkčním profilu vyžaduje TLS listener na portu 8443 důvěryhodný klientský certifikát;
obyčejný HTTP aplikační listener zůstává dostupný pro nakonfigurované volající uvnitř clusteru.
Pro `/api/*` na obou listenerech musí volající navíc předložit OIDC bearer token. Klientský
certifikát naváže TLS spojení, ale sám o sobě neautentizuje požadavek na API. Nastavení
`bearer-only` vybírá autentizační mechanismus; role a scopes endpointu i samostatně
nakonfigurované autorizační kontroly platí dál. Úspěšný mTLS handshake ani toto nastavení
cesty nedokazují, že byla vynucena konkrétní autorizační politika.

### Autorizační bod OPA (ADR-0034)

`openbank.authz.opa-pdp-producer.enabled: true` zapíná libs-runtime `PolicyDecisionPoint`
nad OPA sidecarem, takže endpointy s `@Authorize` (čtecí most pro AI agenty,
`query.catalog.readonly`) se ptají sidecaru na `OPA_URL` + `OPA_PATH`. GitOps Deployment
spouští sidecar s politikou `product-catalog-opa-bundle`. `AUTHZ_ENFORCE` je ve výchozím stavu
`false` (advisory): zamítnuté nebo nedostupné rozhodnutí se zaloguje na WARN a požadavek
pokračuje. Požadavek odmítne až `AUTHZ_ENFORCE=true`.

Rozhodovací a řídicí API naslouchá pouze na loopbacku podu (`127.0.0.1:8181`). Kubelet sondy používají samostatný diagnostický listener na portu 8282, který poskytuje pouze health/metrics, nikoli API politik a dat. Přístup ze stejného namespace rozhodovací listener nezpřístupňuje.

Při vynucování OPA samotná role `ROLE_API` nepovoluje `catalog.read` ani `catalog.list`,
včetně bankovních kompatibilních endpointů produktů a poplatků. Stejné akce chrání i obecný
katalog: API klient spoléhající pouze na `ROLE_API` potřebuje existující grant pro pojmenovanou
identitu a scope (například penzijní služba s `CATALOG_SCOPE_READ`). Zděděné čtecí granty main
pro operator/admin zůstávají beze změny. Lidskému účtu s `ROLE_VIEWER` zůstává čtení dostupné;
stroj ani neznámá identita tento zaměstnanecký grant nepoužijí. Syntetická čtecí cesta si
ponechává pouze grant pro svou pojmenovanou identitu a scope. Jde o vědomé odmítnutí obecných
API klientů, aby se nerozšířila hranice oprávnění stávající main policy.

Čtení passport grantů má vlastní akce: `GET /api/v2/passport-grants` je
`catalog.passportGrant.list`, `GET /api/v2/passport-grants/{grantId}` a
`POST /api/v2/passport-grants/simulate` jsou `catalog.passportGrant.read`. Díky nim lze volajícímu
povolit tato čtení bez zbytku katalogu. Každý grant na `catalog.read` nebo `catalog.list` se
vztahuje i na odpovídající passport akci (`catalog_read_actions` v politice služby,
`catalog_read_equiv` v `rest.rego`), takže oddělením žádný stávající čtenář o přístup nepřišel.
Jediný grant napsaný jen pro nové akce je `service-mcp-catalog-read`: povoluje identitu
`service-account-openbank-mcp`, pojmenovanou jménem, s rolemi `ROLE_API` i `CATALOG_SCOPE_READ`
(client scope `catalog:read` klienta `openbank-mcp` v Keycloaku), a to jen pro obě passport akce.
Nedosáhne na čtení produktů, poplatků, nabídek ani revizí a na žádný zápis. mcp-service tyto
endpointy volá přes mTLS listener na portu 8443.

## Health checky

- **Liveness:** `:8085/q/health/live` — JVM + ArC běží.
- **Readiness:** `:8085/q/health/ready` — zahrnuje extension-provided readiness datového zdroje.

## FinOps workload tier (ADR-0057)

Katalog je **stavová služba s bezstavovými aplikačními replikami**: trvalý stav vlastní PostgreSQL. Aplikace je teoreticky vhodná pro HTTP scale-to-zero, ale přímí bankovní volající dnes drží minimum na jedné replice; tuto provozní hranici zachycuje ADR-0083. Změna se musí opřít o měření provozu a chování závislostí.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Poznámky |
|---|---|---|
| Dostupnost | 99,5 % | služba referenčních dat, ne money-path |
| Latence p95 GET | < 50 ms | návrhový cíl včetně PostgreSQL I/O |
| Cold start | v rámci timeoutů volajících | musí se měřit přes KEDA proxy cestu |
| Chybovost | < 0,1 % 5xx | |

## Runbooky

- **Zastaralé nebo špatné ceny v admin UI** — UI musí číst `GET /api/v1/fees`; ověř, že nespadá na napevno zadrátovaný seznam. Zkontroluj `fees[]` a `status` produktu přes `GET /api/v1/products/{id}`.
- **Požadován zákaznický seznam** — ve v1 veřejná projekce neexistuje. Nevystavuj autentizovaný operátorský seznam; použij až publikovanou projekci v2.
- **Stav chybí po restartu** — jde o incident: stav je v PostgreSQL. Ověř cílovou databázi, historii Flyway a obnovu; seeder nikdy nepřepisuje neprázdné úložiště.
- **Certifikát přijat, ale API vrací 401** — přilož také platný OIDC bearer token. Token a issuer
  kontroluj odděleně od TLS certifikátu; samotný certifikát není identitou pro API.
- **Duplicitní code při create** — `409`; zvol unikátní `code`.
- **Standalone consumer zaostává** — pokračuj na `GET /api/v2/events` od posledního potvrzeného
  opaque cursoru; zpracování musí být idempotentní podle event `id`.
- **Rollback na starší v1 binárku změnil bankovní produkt** — při návratu aktuální verze porovná
  startup reconciler a následně každých 30 sekund `products.row_version` s uloženým watermarkem a
  vytvoří/obnoví v2 draft. Oboustrannou změnu odmítne jako konflikt; řeš ji přes normální
  author/publish tok a neupravuj audit ani outbox ručně.

## Release

Vydávaný komponent (má `version.txt`). Verzování/changelog vlastní release-please z Conventional Commits ([ADR 0029](../../../../docs/adr/0029-versioning-release-and-governance-as-code.md)). Neupravuj `version.txt` ručně ve feature PR. Změny API kontraktu zvedají `openapi.yaml:info.version` nezávisle ([ADR 0048](../../../../docs/adr/0048-decouple-api-contract-version-from-service-release-version.md)).

### Vydání s Flyway V24 (#18049)

V24 zaznamenává verzi zámku, při které vzniklo každé schválení role z doby před #18049. Nasazujte jej tak, aby
žádný starý pod už neobsluhoval zápisy draftů: strategie `Recreate` nebo `maxSurge: 0`, případně zmrazte úpravy
draftů do dokončení nasazení. Zápis draftu starým podem by schválení daného draftu osiřel jako před opravou.
Draft, jehož schválení skončí pod dvěma různými digesty, odpoví na schválení i publikaci 409 („split across
digest bindings") a uvede počet digestů se schválením (role zůstávají ve výpisu schválení pro čtenáře evidence). Zápis beze změny rozdělení ponechá, stejně
jako návrat k obsahu, který už byl na tomto draftu schválen: změňte obsah na hodnotu, která na tomto draftu nikdy
schválena nebyla, a schválení sesbírejte znovu.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.
