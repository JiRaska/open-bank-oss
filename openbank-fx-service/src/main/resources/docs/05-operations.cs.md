# Provoz

## Build & běh

```bash
# Build (lokálně, fast-jar — nikdy uber-jar)
./gradlew :openbank-fx-service:quarkusBuild

# Dev mód (live reload; OIDC vypnuto v %dev)
./gradlew :openbank-fx-service:quarkusDev

# Generický build/push image (build na hostu, ne in-Docker Gradle)
openbank-infra/scripts/build-push-service.sh fx-service
```

Lokální brána před PR: `./gradlew detekt ktlintCheck koverVerify build`. Kover line floor je **40 %** (money-path baseline dle `rules.yaml`; aspirační cíl 70 %).

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Endpointy

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/fx/...` | 8119 | byznys REST API |
| `/api/v1/fx/cnb/...` | 8119 | ingest/čtení ČNB fixingu |
| `/api/v1/info` | 8119 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8119 | Swagger UI |
| `/q/openapi` | 8119 | OpenAPI spec |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (tato dokumentace, management port) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management rozhraní je na **portu 8085**, root-path `/q` (`quarkus.management`). Zapojeny jsou SmallRye Health, Micrometer/Prometheus a OpenTelemetry (OTLP → `:4317`).

## Konfigurace

| Env var | Default | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB heslo — **v prod nutno přepsat přes Vault (ADR 0017)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `CNB_FEED_URL` | `https://www.cnb.cz/.../denni_kurz.txt` | feed ČNB fixingu |
| `CNB_CURRENCIES` | `EUR,USD,GBP` | měny ingestnuté z ČNB fixingu |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | sankční screening |
| `AML_SERVICE_URL` | `http://localhost:8117` | úložiště AML případů |

Datasource: `postgresql://localhost:5432/openbank_fx`. Kafka bootstrap: `localhost:29092`. OIDC issuer: `http://localhost:8080/realms/openbank`, klient `openbank-services`. OIDC je **vypnuto** v `%dev` a `%test`. Rate limit: `openbank.rate-limit` (max 200 souběžných requestů). Outbox poll: 5s. Bezpečnostní response hlavičky (HSTS, CSP `default-src 'self'`, X-Frame-Options DENY atd.) jsou nastaveny v `application.yaml`.

## Serverless tier (ADR-0057)

`fx-service` je **money-path** služba (`rules.yaml: money_path_services`). Volání `POST /convert` je **synchronní peněžní skok** se synchronním downstream voláním screeningu, takže latence cold-startu je nepřijatelná → **Tier T0 — Always-on** (`minReplicas ≥ 1`, nikdy neškáluje na nulu), s PodDisruptionBudget pro krytí dobrovolných výpadků. Sestup pod T0 vyžaduje threat model ADR-0030 + 2 schválení (T0 je pro money-path „posvátný").

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC. Restart podu při selhání.
- **Readiness:** `/q/health/ready` (port 8085) — DB pool + Kafka producer + konfigurace downstream klientů.

Flyway má `connect-retries: 10` / `connect-retries-interval: 2S`, takže pod toleruje DB ještě-nepřipravenou při bootu.

## SLO

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % | `up{service="openbank-fx-service"}` |
| Latence p95 GET kurz | < 100 ms | `http_server_requests_seconds` |
| Latence p95 POST convert | < 500 ms | zahrnuje synchronní sankční screen |
| Outbox lag | < 30 s | stáří PENDING řádku (poll 5s, batch 25) |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Konverze uvízlé v PENDING

PENDING znamená, že screening řekl REVIEW nebo byla sanctions-service nedostupná.
1. Zkontroluj zdraví sanctions-service: `curl $SANCTIONS_SERVICE_URL/q/health/ready`.
2. Zkontroluj logy fx-service na `SCREENING_UNAVAILABLE` / `AML_HOLD`.
3. Pro každou PENDING konverzi by měl existovat AML případ v `aml-service` — řešení jde přes životní cyklus AML případu, ne opětovným POST convert (idempotency key vrátí jen PENDING záznam).

### Rostoucí outbox lag

1. `SELECT count(*) FROM fx_outbox WHERE status='PENDING'`.
2. Zkontroluj dostupnost Kafky a stav circuit breakeru dispatcheru v logu (`FxOutboxDispatcher`).
3. Prohlédni `last_error` na uvízlých řádcích. Dispatcher opakuje automaticky každý 5s poll.

### Chybí ČNB fixing pro dnešek

1. Proběhl cron 14:40 Europe/Prague? `kubectl logs -l app=openbank-fx-service | grep "ČNB fixing"`.
   Každý pod navíc spustí stejnou ingestaci zhruba 30 s po startu (`openbank.cnb.initial-delay`, opakuje se každých `openbank.cnb.startup-every`, výchozí 24h; v testech `"off"`). Ingestace je idempotentní pro pracovní den, takže pod nastartovaný po 14:40 si fixing dne stáhne a zaznamená úspěch workflow, místo aby až do cronu dalšího dne hlásil `openbank_workflow_success_recorded == 0`.
2. Backfill ručně (idempotentní): `POST /api/v1/fx/cnb/ingest?date=YYYY-MM-DD` s `ROLE_OPERATOR`.
3. Ověření: `GET /api/v1/fx/cnb/rates/EUR`.

### Žádný platný SPOT kurz / kurz expiroval

`POST /convert` selže, když pro pár neexistuje platný SPOT kurz (seed kurzy mají platnost 1 den). Zajisti čerstvý interní/ECB SPOT kurz pro pár; ČNB fixing je `INDICATIVE` a pro vypořádání konverze se **nepoužívá**.

## Deploy / release

- Per-service CI buildí jen na změněných cestách; `version.txt` vlastní **release-please** (neměň ručně ve feature/fix PR).
- `openapi.yaml:info.version` je samostatná osa (ADR-0048) klasifikovaná z OpenAPI diffu.
- GitOps: ArgoCD přebírá nový image tag; u konfliktů image tagu ber `--ours` (čerstvě sestavený), nikdy slepě `--theirs`.

## Produkční mTLS volání AML služby

Produkční REST klient AML používá pojmenovanou konfiguraci TLS `aml-authority` a listener AML služby na portu 8443, který vyžaduje klientský certifikát. Nasazení dodává klientský certifikát a svazek důvěryhodné privátní CA; vyžaduje se TLS 1.3. Pokud volání AML po nasazení selhává, zkontrolujte společně klientský certifikát a CA, produkční URL REST klienta a síťovou politiku k listeneru. Lokální vývoj a testy nadále používají HTTP fixture; úspěšný lokální HTTP test sám neprokazuje navázání TLS v nasazení.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `fx.convert`.

Ověřte měnový pár, částky, směr převodu a použitý kurz. Při provedení znovu zkontrolujte platnost nabídky.

Na adrese `/api/v1/fx/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `fx.approval.read`
a pro PATCH `fx.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.fxDisposition`. Relace musí
   zahrnovat roli operátora nebo správce, `agent:view`, `agent:execute`,
   `operator-approvals:decide` i příslušnou roli služby. Schvalovatel v konzoli po dodatečném ověření
   zkontroluje podklady, znovu zadá UUID žádosti a jednou potvrdí svou volbu
   (ADR-0224 D7).
3. PATCH předá výslovný hlas `approve` a přesné hodnoty `requestFingerprint`,
   `action` a `createdAt` z GET. Služba znovu ověří obě identity a uloží
   jedno konečné rozhodnutí. Po `APPROVED` může pouze původní zadavatel
   zopakovat totožný příkaz s `X-Approval-Id` při zachování pravidel pro
   podpis, případné silné ověření klienta a idempotenci. Stav `REJECTED` tento návrh uzavírá.

Při 401/403 ověřte přihlášení, oprávnění a nezávislost schvalovatele.
Při 404/409 znovu načtěte frontu služby. Po vypršení časového limitu nejdřív
ověřte výsledek podle záznamu žádosti a identifikátoru volání. Podklady
ani otisk požadavku neukládejte do logů.

**Provozní ověření.** Při `AUTHZ_FOUR_EYES_NATIVE=true` (výchozí nastavení knihovny)
vyžadují uvedené příkazy obsluhy kladné rozhodnutí autorizační politiky, silné přihlášení
a dvě různé fyzické osoby. Odpověď `202` obsahuje `status: PENDING_APPROVAL` a `approvalId`.
Po nezávislém schválení zopakuje původní zadavatel nezměněný požadavek s hlavičkou
`X-Approval-Id: <approvalId>`. Používá-li příkaz klíč idempotence, zachovejte stejný klíč.
Před dalším pokusem ověřte konečný stav. Přepínač `AUTHZ_FOUR_EYES_ENFORCE` řídí ostatní
akce. Po nasazení ověřte úložiště, frontu, zamítnutí vlastního hlasu, nezávislý hlas
a ochranu před dvojím provedením.
