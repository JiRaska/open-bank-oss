# Provoz

## Build & běh

```bash
# Build (lokálně, fast-jar — nikdy uber-jar)
./gradlew :openbank-customer-edge:quarkusBuild -Dquarkus.package.jar.type=fast-jar

# Dev mode (live reload)
./gradlew :openbank-customer-edge:quarkusDev

# Kontejnerový image (z openbank-infra/)
openbank-infra/scripts/build-push-service.sh customer-edge
```

Image staví `.github/workflows/Dockerfile.deploy` z fast-jaru sestaveného na hostu — runtime base `openbank-golden-runtime` (Temurin 25 jlink + CDS na distroless/cc, glibc, #3354; ADR-0410), non-root uživatel `openbank` (uid 100 / gid 101), `-XX:+UseZGC`, port 8128. `openbank-customer-edge/Dockerfile` nic nestaví (#3016); pipeline z něj čte jedinou věc, řádek `EXPOSE`.

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/customer/v1/...` | 8128 | zákaznické REST API (proxy) |
| `/api/v1/info` | 8128 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8128 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8128 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness (management port) |
| `/q/metrics` | 8085 | Prometheus (management port) |

Pozor na **oddělený management port 8085** (`quarkus.management.port`), aby probey a metriky nebyly exponovány na internet-facing 8128.

## Konfigurace

| Property / env var | Default | Účel |
|---|---|---|
| `quarkus.http.port` | `8128` | app port |
| `quarkus.management.port` | `8085` | health/metrics port |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://keycloak.iam.svc:8080/realms/openbank-customers` | validace příchozího JWT (fetch JWKS) |
| `QUARKUS_OIDC_TOKEN_ISSUER` | `https://kc.open-bank.tech/realms/openbank-customers` | **připnutý veřejný issuer** zákaznických tokenů |
| `openbank.upstream.token-url` | `http://keycloak.iam.svc:8080/realms/openbank` | token endpoint operátorského realmu (M2M) |
| `openbank.upstream.client-id` | `openbank-edge` | M2M client id |
| `OPENBANK_UPSTREAM_CLIENT_SECRET` | *(žádný)* | **M2M client secret — dodán za běhu (Vault); musí být nastaven, jinak každé upstream volání 401→502** |
| `openbank.upstream.connect-timeout-ms` | `5000` | connect timeout upstreamu |
| `openbank.upstream.request-timeout-ms` | `10000` | per-request timeout upstreamu |
| `ACCOUNT_SERVICE_URL` … `STATEMENT_SERVICE_URL` | in-cluster DNS | báze URL upstreamů (jedna na proxovanou službu) |

> **Past (ze zdrojových komentářů):** **nedeklarujte** `client-secret` v `application.yaml` s expanzí `${UPSTREAM_OIDC_CLIENT_SECRET:}` — název property ve formě ENV se rozlišuje nespolehlivě a tiše vrátí `""`, čímž každý fetch tokenu skončí 401. Dodejte ho přes env var `OPENBANK_UPSTREAM_CLIENT_SECRET` (standardní mapování ENV→dotted-property).

## Sdílený dočasný stav

Nearby-payment sessions jsou uložené ve sdíleném Redis, ne v lokální paměti podu, takže token příjemce může rozřešit kterákoli replika customer-edge. Každá session expiruje po pěti minutách; při změně backendu zachovejte dostupnost Redis a stejné chování TTL napříč replikami. Životní cyklus `check`/`build` spouští test sdílení session v samostatném JVM po běžné testovací sadě; samotný `:openbank-customer-edge:test` tento test nespustí.

## Health checky

- **Liveness:** `/q/health/live` (port 8085) — běží JVM + ArC.
- **Readiness:** `/q/health/ready` (port 8085) — SmallRye Health. Jelikož je edge bezstavový, nemá DB/Kafka readiness bránu; dosažitelnost Keycloaku/upstreamů se sleduje při requestu (degraduje na 401/502), ne selháním readiness.

## FinOps workload tier (ADR-0057)

Edge je **bezstavová HTTP request/response služba** — kanonický kandidát na **Tier T1 (HTTP → 0)**: škálovat z/na nulu podle příchozího HTTP (KEDA HTTP add-on / Knative), protože Quarkus fast-jar startuje za studena v desítkách milisekund. **Není** to money-path always-on (T0) služba (viz [06 — Compliance](./06-compliance.md)). Dle ADR-0057 se tier odvozuje z naměřeného provozu, ne přiřazuje ručně; T1 je default pro čistou HTTP edge.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % | Prometheus `up{service="customer-edge"}` |
| Latence p95 GET (proxované čtení) | < 250 ms | `http_server_requests_seconds{quantile=0.95}` (zahrnuje jeden upstream hop) |
| Latence p95 POST (iniciace platby, obohacená) | < 600 ms | zahrnuje 1–2 upstream resolution hopy + volání initiate |
| Chybovost | < 0,5 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` (502 = transport upstreamu) |

## Runbooky

### Všechna upstream volání vrací 502

Symptom: každé proxované volání vrací `{"error":"upstream unavailable"}`.

1. **Nejdřív zkontroluj M2M secret** — chybějící/prázdný `OPENBANK_UPSTREAM_CLIENT_SECRET` způsobí, že `client_credentials` vrátí 401, což edge vyhodí jako 502. Ověř, že env var/secret je namountován.
2. Zkontroluj dosažitelnost token endpointu: `openbank.upstream.token-url` (operátorský realm) se resolvuje a odpovídá 200 na `client_credentials` POST.
3. Zkontroluj DNS/dosažitelnost upstreamu pro dotčenou `*_SERVICE_URL`.
4. Prohlédni logy: `kubectl logs -l app=customer-edge | grep "upstream call to"` — loguje se selhávající URL + třída výjimky.

### 401 na každé autentizované cestě

1. Ověř, že příchozí token je z realmu `openbank-customers` a není expirovaný.
2. Ověř, že `QUARKUS_OIDC_TOKEN_ISSUER` odpovídá `iss` tokenu (veřejný KC host) — issuer je připnutý nezávisle na URL pro fetch JWKS.
3. Ověř, že JWKS je dosažitelné na `QUARKUS_OIDC_AUTH_SERVER_URL` (in-cluster KC).

### Veřejná onboarding cesta vrací 401

`POST /onboarding/start` musí být anonymní. Pokud vrací 401, ověř `quarkus.http.auth.proactive=false` a že cestu obsluhuje `OnboardingResource` (bez třídního `@RolesAllowed`), ne `CustomerEdgeResource`.

### 403 na čtení, které zákazník očekává jako své

Toto je IDOR ochrana fungující dle návrhu: `accountId` se neresolvoval na party z JWT. Ověř, že účet patří volající party v account-service; vrací se 403 (ne 404) záměrně, aby se předešlo existenčnímu oraclu.

### CustomerEdgeClosedPartyLookupFailing

Edge se ptá party-service na stav party volajícího a uzavřenou odmítá. Tato čtení už deset minut selhávají. Požadavky
jdou dál bez kontroly, takže zákazníci nejsou zablokovaní, ale uzavřená party může být obsloužena, dokud čtení
nezačnou zase fungovat.

1. Zkontroluj party-service: readiness, restarty a latenci `GET /api/v1/parties/{id}`. Edge čeká nejvýše jednu
   sekundu, takže stačí i pomalá party-service.
2. Je-li v pořádku, zkontroluj cestu z edge: network policy, servisní token edge a řádek logu edge
   `party status could not be read`.
3. Potom není co opravovat. Neúspěšné čtení se zopakuje po 30 sekundách a alert skončí, když pět minut žádné
   neselže.

## Tracing

Edge používá `quarkus-opentelemetry`, takže každý příchozí požadavek otevře serverový span a Redis klient i odchozí REST volání se připojí do stejného trace. OTLP endpoint a argument sampleru dodává nasazený manifest. `CustomerEdgeTraceContractIT` fixuje trace kontrakt: požadavek na WebAuthn challenge a jeho Redis `SET` sdílejí jeden trace a nemají chybový span.

## Pojmenování metrik

Každý vlastní čítač Micrometeru se registruje s předponou `openbank.` (CI brána `metric-name-prefix` odmítne nové jméno bez předpony). Prometheus převádí tečky na podtržítka a k čítačům přidává `_total`: `openbank_onboarding_funnel_events_total{step,action}`, `openbank_credit_funnel_events_total{step,action}`, `openbank_feedback_submissions_total` a `openbank_feedback_emit_failures_total`. Dřívější názvy bez předpony (`onboarding_funnel_events_total`, `credit_funnel_events_total`, `feedback_submissions_total`, `feedback_emit_failures_total`) se po nasazení této verze už nevydávají, takže dashboardy a alerty musí používat názvy s předponou; PrometheusRules v repozitáři to již dělají.

## Identifikátory analytických událostí

Události onboardingového trychtýře, zpětné vazby a úvěrového trychtýře nyní nesou `eventId` (UUIDv7) vygenerované producentem. Vzniká jednou pro každou událost a je serializováno do jediného odesílaného těla, takže opakované odeslání na úrovni brokeru nese stejné id. Je to deduplikační klíč analytics-sinku: bronze deduplikuje podle `(aggregate_type, aggregate_id, event_id)`, takže opakované doručení už nezapíše druhý řádek. Pole je v AsyncAPI kontraktu událostí volitelné a aditivní (verze 1.1.0). Opakování HTTP požadavku na straně klienta je nová událost s novým id. Zákaznická auditní událost nese `eventId` vygenerované producentem také (audit-service ho používá jako id záznamu); je to ploché tělo popsané schématem `AuditEvent` (verze kontraktu 1.3.0).

## Deploy / release

- Per-service path-scoped CI buildí jen při změně `openbank-customer-edge/src/main/**`; verzi spravuje release-please (`version.txt` = `0.9.0`; ručně needitovat).
- Build image → push do registry; ArgoCD vyzvedne nový tag.
- Zákaznický ingress aplikuje rate limit per IP (`limit-rps`) jako první linii obrany proti zneužití (ADR-0065 / ADR-0069); hlubší bot/spam hardening na `/onboarding/start` je follow-up Fáze 2 ADR-0069.

## Ověření kontraktů s ostatními službami

Edge vrací odpovědi o reklamacích beze změny. `CustomerDisputeViewTest` čte kontrakt, který publikuje dispute-service, a ověřuje, že jeho zákaznický pohled neuvádí jména pracovníků ani interní důvody.

## Tech stack

| Komponenta | Verze |
|---|---|
| Kotlin | dle `libs.versions.toml` (fleet-wide) |
| Quarkus | 3.x (RESTEasy Reactive, OIDC, SmallRye Health/OpenAPI, config-yaml) |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime, ZGC) |
| HTTP klient (odchozí) | JDK `java.net.http.HttpClient` (HTTP/1.1) |

Přesně připnuté verze jsou za běhu v payloadu `/api/v1/info`.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Souhrnný časový limit schránky notifikací

Sjednocená schránka notifikací volá notifikační službu pro každou stranu v rámci jednoho souhrnného časového limitu. Limit se měří monotónními hodinami a každé čekání (získání povolení, čekání na dokončení, časový limit HTTP volání) se zkracuje o zbývající rozpočet. Po vyčerpání rozpočtu endpoint odpoví `NOTIFICATIONS_UNAVAILABLE`, místo aby čekal na sekvenční časové limity. Konfigurace ani kontrakt se nezměnily.

## Testovací převod mezi vlastními účty (#7284)

Vyhrazená zákaznická trasa ověřuje syntetický požadavek a token servisního účtu
`openbank-synthetic-transfer`. Nastavte `openbank.synthetic-transfer.party-id`,
`openbank.synthetic-transfer.source-account-id` a `openbank.synthetic-transfer.target-account-id`
pro izolovanou sandboxovou sadu. Subjekt musí být ve službě Party aktivní s klasifikací SYNTHETIC
a vlastnit oba účty. `GET /customer/v1/synthetic/transfers` vrací ověřené sadě aktuální datum
účtování v zóně Europe/Prague. POST na stejné cestě přijímá toto datum a směr převodu. Vyhrazená
trasa Transaction vyžaduje ověřený Edge a stejný syntetický původ.

## Diagnostika odmítnutí relace aplikace při připojení MCP

Prometheus čítač `openbank_edge_mcp_native_app_rejected_total` se zvýší, když zapnutá nativní
cesta Connect odmítne relaci aplikace před voláním služby Delegation. Odpověď zůstává obecná
HTTP 403. Přidává se pouze pevně vymezený štítek `reason`.

| Důvod | Kontrola |
| --- | --- |
| `ACTING_FOR` | Požadavek obsahoval neprázdnou hlavičku pro zastupování. Ověřte osobní profil v aplikaci. |
| `ACTOR` | Token obsahoval údaj o zastupujícím aktérovi. Ověřte, že požadavek používá vlastní relaci zákazníka. |
| `CLIENT` | Klient tokenu neodpovídal vlastní bankovní aplikaci. Ověřte přihlašovací tok aplikace. |
| `AUDIENCE` | V publiku tokenu chybělo `openbank-edge`. Ověřte mapování v zákaznickém realmu a tok, který token vystavil. |
| `SUBJECT` | Identita relace chyběla, byla prázdná nebo příliš dlouhá. Ověřte formát tokenu na syntetickém účtu. |
| `PARTY` | Identifikátor klienta chyběl nebo nebyl v kanonickém formátu UUID. Ověřte mapování a atribut syntetického účtu. |

Porovnejte nárůst podle důvodu v testovacím okně s počty HTTP požadavků v Customer Edge a Delegation.
Čítač pokrývá pouze ověření vlastní relace aplikace. Při HTTP 403 bez odpovídajícího nárůstu
ověřte dřívější autorizaci nebo odpověď navazující služby. Hodnoty tokenů, atributů a hlaviček
do diagnostiky neukládejte.

## Odmítnutí ověření passkey pro nativní MCP

Čítač `openbank_edge_mcp_native_proof_rejected_total` rozlišuje, kde se nativní Connect po ověření
relace aplikace zastavil. Jediný nový štítek je pevně vymezený `reason`.

- `EXPIRED`, `CHALLENGE_INVALID`, `CHALLENGE_MISSING` a `CONTEXT_MISMATCH` označují výzvu
  nepoužitelnou pro aktuální připojení. Zahajte nové připojení v asistentovi.
- `CREDENTIAL_UNKNOWN`, `OWNER_MISMATCH`, `ASSERTION_INVALID` a `ASSERTION_CONFLICT` označují
  odmítnutí při kontrole klíče, vlastníka, podpisu nebo uložení výsledku ověření.
- `AGE_MISSING`, `AGE_INVALID` a `AGE_TOO_YOUNG` označují neplatné nebo nedostatečné stáří klíče
  ověřené serverem. U starších záznamů zapíše první čas běžné úspěšné ověření passkey.
  Od tohoto ověření musí uplynout 72 hodin.

Ověřte nárůst čítače ve stejném testovacím okně jako HTTP 403. Veřejná odpověď zůstává obecná.
Metrika neobsahuje identifikátory klíčů, odkazy na požadavky ani hodnoty tokenů.

## Výjimky pro stáří nativní passkey MCP v sandboxu

Správa výjimek je ve výchozím nastavení vypnutá. Pravidlo 72 hodin platí, dokud služba Party
nepotvrdí současně aktivní syntetickou fyzickou osobu a platnou výjimku. Přihlášený
administrátor ji může zapsat nebo odvolat v administraci. Nejkratší nastavitelná lhůta je jedna
minuta a výjimka vyprší nejpozději za 24 hodin. Party ukládá aktéra, čas, důvod a změnu v jednom
záznamu. Ověření stáří na základě existujícího záznamu passkey, vlastnictví, podpis a samostatná
kontrola stáří zařízení pro SCA zůstávají povinné.

### Platnost passkey pro MCP ve sdíleném sandboxu

Customer Edge načte pravidlo z Party pro aktivní fyzickou osobu. Platné individuální pravidlo pro syntetický profil má přednost. Pokud služba odmítne běžného zákazníka u syntetické výjimky a sdílené pravidlo je zapnuté, Edge ověří jeho způsobilost samostatně podle sdíleného pravidla. Nedostupné, neplatné, vypršené nebo odvolané pravidlo ponechá výchozí hodnotu. Výchozí doba je 72 hodin a minimální nastavitelná doba je jedna minuta. Ověření podpisu WebAuthn a samostatná pravidla SCA zůstávají v platnosti.

`EDGE_SANDBOX_MCP_NATIVE_AGE_POLICY` zapínejte pouze ve sdíleném sandboxu. Výchozí hodnota je false.

## Příchozí OIDC bez client-id

Příchozí blok `quarkus.oidc` (JWT zákazníků z realmu zákazníků) neuvádí `client-id`. Client-id způsobí, že Quarkus introspekuje jako tento klient každý token, který nelze ověřit proti JWKS, a bez `credentials.secret` odpoví Keycloak `401 invalid_client`. Tokeny zákazníků jsou podepsané JWT ověřované lokálně proti JWKS a připnutému issueru, identita klienta není potřeba. Tenant navíc vyžaduje `aud=openbank-edge`: klienti `openbank-app` a `openbank-synthetic-retail` dostávají tuto audience z existujících audience mapperů realmu `openbank-customers`. Přihlášení pomocí passkey před vrácením zákaznického tokenu provede výměnu zpět na klienta `openbank-app`. Pokud je platně podepsaný token odmítnut s 401, ověř jeho issuer a audience a zkontroluj odpovídající client scope nebo mapper realmu; kvůli chybějícímu mapperu nerozšiřuj povolené audience. Proměnná `OIDC_CLIENT_ID` už neexistuje. Kontrola: CI gate `oidc-inbound-introspection-secret`.

## Identita auditní události

`EdgeAuditPublisher` vygeneruje pro každou auditní událost jedno UUIDv7 `eventId` (`Ids.newId()`) a zapíše ho do jediného těla odeslaného na `openbank.customer.audit`. audit-service používá `eventId` od producenta jako neměnné ID auditního záznamu (má přednost před `ce-id` i před adresou Kafka topic/partition/offset), takže opakované doručení z brokeru nebo replay z dead-letter fronty podle samotného těla skončí na stejném řádku a nevznikne duplicita v append-only úložišti. Položka `details` pojmenovaná `eventId` se ignoruje; vygenerované ID nelze přepsat.

## Podpis opakovaných pokynů (#15759)

`RECURRING_SCA_ENFORCE` (výchozí `false`) zapne u přímo zakládaných trvalých příkazů a souhlasů s inkasem povinný podpis
zákazníka. Aplikace jej umí od verze v0.40.0, starší ukáže neúspěšné založení. Před zapnutím si přečtěte
`openbank_edge_recurring_sca_total` podle `operation` a `outcome`:

| Výsledek | Význam |
|---|---|
| `would_refuse` | vypnuto, výzva nepřišla |
| `challenge_not_checked` | vypnuto, výzva přišla a nespotřebovala se |
| `exempt` | příjemcem je vlastní účet zákazníka; podpis není potřeba, v obou polohách |
| `authorised`, `refused` | zapnuto |

I současná aplikace posílá první požadavek bez výzvy, takže `would_refuse` ukazuje objem, ne počet starých aplikací.
Po zapnutí přidá současná aplikace na každý pokyn jedno `refused` a jedno `authorised`. Výrazně více `refused` než
`authorised` znamená zákazníky, kteří pokyn nedokončí. Vypnutí vrátí původní chování.

## Zvýšení minimální verze aplikace

Hodnoty pro `GET /customer/v1/app/version-policy` jsou proměnné prostředí kontejneru `customer-edge` v `openbank-infra/gitops/components/customer-edge/customer-edge.yaml`. Všechny jsou volitelné. Pro druhou platformu je místo `IOS` v názvu `ANDROID`.

| Proměnná | Hodnota |
|---|---|
| `OPENBANK_EDGE_APP_VERSION_POLICY_IOS_MINIMUM_VERSION` | nejnižší podporovaná verze `x.y.z`; bez hodnoty žádné minimum neplatí |
| `OPENBANK_EDGE_APP_VERSION_POLICY_IOS_LATEST_VERSION` | verze v obchodě `x.y.z`; jen informace |
| `OPENBANK_EDGE_APP_VERSION_POLICY_IOS_STORE_URL` | https adresa stránky v obchodě |

Hodnoty v YAML pište v uvozovkách. Minimum zvyšte až ve chvíli, kdy je daná verze v obchodě pro všechny: zákazníci pod ním aplikaci nepoužijí, dokud ji neaktualizují. Minimum vyžaduje i poslední verzi téže platformy, aby se odhalil překlep, který by minimum posunul nad ni. Prázdná hodnota znamená totéž co žádná: žádné minimum neplatí.

Chybný tvar verze, minimum bez poslední verze nebo vyšší než ona, nebo adresa bez https zastaví nový pod při startu. Rollout pak nepokračuje a běžící pody drží staré hodnoty. Překlep v názvu proměnné se nepozná; po rolloutu si přečtěte veřejnou cestu.

Změna platí po merge, synchronizaci Argo CD a canary rolloutu, který na pět minut čeká s jedním novým podem vedle starého. Do jeho konce závisí odpověď na podu. Klienti pak mohou ještě pět minut držet odpověď v cache. Snížení nebo zrušení minima jde stejnou cestou. Nainstalovaných verzí aplikace bez této kontroly se nic z toho netýká.
