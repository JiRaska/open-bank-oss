# Provoz

## Build & běh

```bash
# Build (fast-jar — nikdy uber-jar, dle GitOps pravidel CLAUDE.md)
./gradlew :openbank-clearing-service:quarkusBuild

# Dev mód (live reload; OIDC vypnut v %dev)
./gradlew :openbank-clearing-service:quarkusDev

# Lokální gate před PR
./gradlew detekt ktlintCheck koverVerify build
```

Coverage floor: Kover LINE bound `minValue = 40` (vyjímá třídy anotované `@Path`, `@ApplicationScoped`, `@RegisterForReflection`). Jako money-path služba se efektivní floor postupně zvyšuje a nesmí být nikdy snížen.

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Endpointy & porty

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/clearing/...` | 8124 | byznys REST API |
| `/api/v1/info` | 8124 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 (mgmt) | **Docs-as-Service** (tato dokumentace) |
| `/api/docs` | 8124 | Swagger UI (`always-include: true`) |
| `/q/openapi` | 8124 | OpenAPI spec |
| `/q/health` | 8085 (mgmt) | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 (mgmt) | Prometheus (Micrometer) |

**Management rozhraní** je zapnuto (`quarkus.management.enabled: true`) na portu **8085**, host `0.0.0.0`, root-path `/q`. Aplikační HTTP běží na **8124**.

## Konfigurace

| Konfig / env var | Výchozí | Účel |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — **v produkci MUSÍ být přepsáno přes Vault** |
| `quarkus.datasource.reactive.url` | `postgresql://localhost:5432/openbank_clearing` | DB |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — v produkci přepsat |
| `quarkus.oidc.auth-server-url` | `http://localhost:8080/realms/openbank` | OIDC issuer |
| `quarkus.redis.hosts` | `redis://localhost:6379` | Valkey |
| Kafka topic | `openbank.clearing.batch.event` | kanál `clearing-events-out` |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | OPA advisory vs enforce |
| `openbank.clearing.batch-size` | `1000` | max položek načtených na cyklus |
| `openbank.clearing.netting-enabled` | `true` | net settlement |
| `openbank.clearing.settlement-cycle-hours` | `4` | kadence cyklu (konfig; rozvrhování TBD) |
| `openbank.outbox.batch-size` | `250` | omezený počet řádků atomicky claimnutých za tick dispatcheru |
| `openbank.outbox.poll-interval` / `initial-delay` | `2s` / `5s` | kadence outbox dispatcheru |
| `openbank.rate-limit.max-concurrent-requests` | `500` | guard souběžnosti |

Placeholdery `CHANGE_ME_LOCAL_DEV_ONLY` musí být v produkci nahrazeny tajemstvími vstříknutými z Vaultu (ADR-0017).

## Health checky

- **Liveness:** `/q/health/live` (mgmt port 8085) — JVM + ArC běží.
- **Readiness:** `/q/health/ready` — připravenost DB / Kafka produceru.

Bezpečnostní response hlavičky jsou nastaveny globálně v `application.yaml` (`X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Content-Security-Policy: default-src 'self'`, HSTS atd.).

## Serverless / workload tier (ADR-0057)

Clearing je **money-path** služba. V modelu čtyř tierů ADR-0057 závisí kandidátní tier na tvaru provozu:

- Zúčtovací práce je inherentně **periodická** (`settlement-cycle-hours: 4`) a outbox dispatcher je rezidentní `@Scheduled` smyčka, což ukazuje spíše na **T2 (event/consumer)** s rezidentním podem než na scale-to-zero.
- Money-path *hot* cesta nemusí scale-to-zero tam, kde je mezera cold-startu nepřijatelná (**T0 — Always-on**, `minReplicas ≥ 1`).
- Skutečný tier je **odvozen z naměřeného provozu** FinOps klasifikátorem, ne ručně přiřazen zde — vázaný tier berte jako **TBD / odvozený klasifikátorem**.

## SLO (cíle)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99.9 % | Prometheus `up{service="openbank-clearing-service"}` |
| Latence p95 GET | < 100 ms | `http_server_requests_seconds` |
| Latence p95 submit | < 300 ms | zápis do DB |
| Outbox lag | < 10 s při návrhové zátěži a zdravém brokeru | stáří pending na `clearing_outbox` |
| Chybovost | < 0.1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Roste outbox lag
1. `SELECT count(*) FROM clearing_outbox WHERE status='PENDING';`
2. Zkontroluj dosažitelnost Kafky pro topic `openbank.clearing.batch.event`.
3. Prohlédni logy dispatcheru: `kubectl logs -l app=openbank-clearing-service | grep ClearingOutboxDispatcher`.
4. Dispatcher atomicky claimuje nejvýše 250 řádků za tick s circuit-breakerem/bulkheadem; trvale
   FAILED řádky nesou `last_error`. Maximální settlement s 1 000 položkami proto potřebuje čtyři
   omezené claimy. Pokud se kvůli latenci brokeru blíží 30s timeoutu dispatcheru, sniž
   `openbank.outbox.batch-size`; není potřeba vracet event ani databázovou migraci.

### Položky visí PENDING v nevypořádatelné měně
`openbank_clearing_unsettleable_pending_items{currency}` > 0 (a WARN `[clearing-cycle] … left unbatched` v každém cyklu) znamená, že byly přijaty položky v měně bez settlement GL páru; cyklus je záměrně nechává PENDING (#11974). Buď založte GL Customer Cash Clearing + Scheme Settlement pro danou měnu (migrace ledgeru + `NetSettlementJournalFactory`) — vypořádají se v dalším cyklu — nebo platby vraťte upstream. Nikdy je ručně nepřesouvejte do dávky jiné měny.

WARN `[clearing-cycle] … have no recorded rail` znamená, že PENDING položky zapsané před V12 nemají rail (#12004); záměrně je nevybere žádný cyklus, aby se nikdy nezúčtovaly na odhadnutém railu. Nastavte jim `clearing_items.rail` na rail, pro který byly předány (podle původní platby), a příští cyklus toho railu je zúčtuje. Sandbox měl v době nasazení V12 0 položek.

### Settle/trigger vrací 500
Tělo je `{ "error": "<zpráva>" }`. Častá příčina: `settleBatch` s neznámým id → `IllegalArgumentException("Batch not found")`. Ověř id dávky; čtení přes `GET /batches/{id}`.

### Flyway checksum mismatch při startu
Nikdy needituj aplikované migrace. Pokud živá DB blokuje start, dočasně nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true` (dle CLAUDE.md), poté po ustálení odstraň. `validate-on-migrate` je zde už `false`.

### Problémy s připojením DB při bootu
`flyway.connect-retries: 10`, `connect-retries-interval: 2S` — služba při startu opakuje připojení k DB; pokud se zacyklí, ověř dostupnost Postgresu.

## Deploy / release

- Per-service path-scoped CI buildí jen změněnou službu. Image build je **fast-jar**, host-side Gradle (`openbank-infra/scripts/build-push-service.sh openbank-clearing-service`).
- **Release osa:** release-please vlastní `version.txt` (aktuálně `0.2.0`); ručně nebumpovat.
- **Konflikty image tagů v GitOps:** u image řádků ber `--ours` (CLAUDE.md), nikdy slepě `--theirs`.
- **Money-path gate:** PR vyžadují 2 schválení + aktuální threat model (`docs/threat-models/openbank-clearing-service.md`).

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

**Rozsah kontroly.** `clearingBatch.settle`.

Zkontrolujte identifikátor celé dávky a rozsah vypořádání. Po opakování příkazu zadavatelem ověřte výsledek v registru zúčtování.

Na adrese `/api/v1/clearing/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_PAYMENTS`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `clearingBatch.approval.read`
a pro PATCH `clearingBatch.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.clearingDisposition`. Relace musí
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
