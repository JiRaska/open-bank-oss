# Provoz

## Build

```
./gradlew :openbank-sca-service:build
./gradlew detekt ktlintCheck koverVerify build   # lokální gate před PR
```

Práh pokrytí (kover): LINE ≥ 40 (money-path baseline; ratchet-only, cíl 70). Kover vyjímá třídy anotované `@Path` / `@ApplicationScoped` / `@RegisterForReflection`.

## Build image a deploy

- **fast-jar, build na hostu** (CLAUDE.md GitOps pravidla). Image skládá `.github/workflows/Dockerfile.deploy`: kopíruje `quarkus-app/` do runtime base `openbank-golden-runtime` (Temurin 25 jlink + CDS na distroless/cc, glibc, #3354; ADR-0410) a běží jako non-root uživatel `openbank` (uid 100 / gid 101) s `-XX:+UseZGC`. `openbank-sca-service/Dockerfile` nic nestaví (#3016) — pipeline z něj čte jedinou věc, `EXPOSE 8110`.
- Generický build: `openbank-infra/scripts/build-push-service.sh sca-service`.
- **Flyway**: `migrate-at-start: true` s 10 connect-retries. Pokud kdy dojde k checksum mismatch na živé DB, dočasně nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true`, pak odeber po ustálení (nikdy nepřepisuj aplikovanou migraci).

## Porty

| Port | Účel |
|---|---|
| 8110 | aplikační HTTP (`/api/v1/sca/**`) |
| 8443 | produkční HTTPS s povinným klientským certifikátem |
| 8085 | management — health, metriky, docs (`root-path /q`) |

Produkční HTTPS vyžaduje důvěryhodný klientský certifikát pro navázání TLS spojení. Na
`/api/*` však certifikát neprokazuje identitu volajícího API: oprávnění `bearer-only` vyžaduje
platný OIDC bearer token na HTTPS i HTTP. Certifikát bez tokenu musí po navázání TLS dostat HTTP
401; klient bez certifikátu nedokončí HTTPS handshake. Kontrola rolí příslušné operace platí dál;
rozhodnutí OPA se vynucují pouze při `AUTHZ_ENFORCE=true`. Test `ScaListenerAuthParityIT` tyto
případy ověřuje na obou portech s produkčním nastavením listeneru a autentizace.

## Health probes

- Liveness/readiness přes `quarkus-smallrye-health` na `/q/health` (management port 8085): `/q/health/live`, `/q/health/ready`.
- Health datasource, Redis a Kafka přispívá do readiness přes příslušná Quarkus rozšíření.

## Serverless tier (ADR-0057)

sca-service je **money-path ⇒ T0** (`rules.yaml: t0_baseline = money_path_services`). T0 znamená `min > 0` replik — **neškáluje se na nulu**, protože studený start v cestě autorizace plateb by přidal latenci do synchronního peněžního toku. Demotace pod T0 vyžaduje aktualizaci threat modelu dle ADR-0030 + [souhlas jedné oprávněné osoby](../../../../../GOVERNANCE.md).

## Pozorovatelnost

- **Metriky:** Micrometer → Prometheus (`/q/metrics`).
- **Trasování:** OpenTelemetry → OTLP endpoint (`OTEL_EXPORTER_OTLP_ENDPOINT`, výchozí `http://localhost:4317`).
- **Logy:** strukturovaný JSON s `traceId` / `spanId` (dev profil přepíná na plain text).

## Konfigurace (env)

| Proměnná | Účel |
|---|---|
| `POSTGRES_PASSWORD` | heslo DB (dev placeholder `CHANGE_ME_LOCAL_DEV_ONLY`) |
| `OIDC_CLIENT_SECRET` | secret Keycloak klienta |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `@Authorize` enforce vs advisory (výchozí `false`) |
| `BUILD_TIME` / `GIT_COMMIT` | BuildInfo pro `/api/v1/info` |

`openbank.sca.idempotency-ttl-seconds` (výchozí 300), `openbank.rate-limit.max-concurrent-requests` (100), `openbank.outbox.poll-interval` (5s) jsou laditelné.

## SLO (cíl)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl |
|---|---|
| Dostupnost | 99,9 % (money-path, T0) |
| `POST /challenges` p95 latence | < 300 ms (vyjma out-of-band akce uživatele) |
| Zpoždění dispatche outboxu | < 15 s (5 s poll + rozpočet na retry) |
| RTO / RPO | 15 min / 5 min |

## Runbooky

### Outbox se nevyprazdňuje
Symptomy: události `DEVICE_ENROLLED` nedorazí do `openbank.sca.events`; řádky `sca_outbox` zaseknuté mimo `SENT`.
1. Zkontroluj konektivitu Kafky a kanál `sca-events-out`; circuit breaker dispatcheru může být otevřený (volume 10, failure ratio 0,5).
2. Prohlédni `last_error` u zaseknutých řádků. Přechodné chyby se opakují (max 2, jitter); trvalá selhání vyžadují opravu downstreamu.
3. Dispatcher polyká chyby scheduleru dle návrhu (scheduler nikdy nespadne) — spoléhej na metriky/logy, ne na restart podu.

### Push/biometrické výzvy se nikdy nedokončí
Očekávané, pokud nebylo posláno žádné rozhodnutí zařízení — **to je korektní fail-closed chování** (ADR-0021), ne chyba. Ověř, že zapsané zařízení skutečně zavolalo `POST /challenges/{id}/decision` s platným podpisem. Nesoulad podpisu vrací `401 InvalidDeviceAssertion`; zkontroluj veřejný klíč zařízení a že podepsaný payload odpovídá `id|decision|amount|currency|creditorIban|reference`.

### Zařízení zapsaná na právnickou osobu (#10281 bod 1)
Od tohoto vydání `POST /parties/{partyId}/devices` vrací `422` pro stranu, která není fyzická osoba (typ v registru jiný než `INDIVIDUAL`/`SOLE_TRADER` nebo neznámý), a `503`, když party-service neodpoví. Řádky zapsané na firmu dříve stále existují a mohou rozhodovat výzvy vystavené pro tu firmu. Odstraň je jako schválenou změnu, nikdy ad hoc:
1. Suchý běh (jen čtení): `SCA_DSN=... PARTY_DSN=... python3 openbank-sca-service/scripts/purge_entity_bound_devices.py > inventory.json`. Výstup obsahuje jen identifikátory, typ strany, algoritmus a čas zápisu.
2. Přilož `inventory.json` ke změnovému záznamu; druhá osoba potvrdí každý řádek. Dotčeným lidem dej vědět, že si zařízení musí zapsat znovu pod vlastním profilem.
3. Proveď se schváleným počtem: `... --apply --expect-count <N> --archive purged.json`. Skript odmítne, pokud se inventura od schválení změnila, řádky nejdřív archivuje a smaže je jedním příkazem.
4. `purged.json` ulož ke změnovému záznamu. Znovu spusť suchý běh: musí hlásit `count: 0`.

Podepisovaný payload výzvy `APPROVAL` má vlastní kanonický tvar: `id|decision|APPROVAL|approvalRequestId|payloadSha256`, u platby navíc `|amount|currency|creditorIban` (částka jako desetinné číslo se dvěma desetinnými místy, měna velkými písmeny, IBAN velkými písmeny bez mezer, hash malými písmeny).

### Redis nedostupný
Selže OTP store a idempotence. Výzvy nelze spolehlivě vytvářet/ověřovat; ber jako tvrdý výpadek závislosti a postupuj dle platformového Redis runbooku. Žádná trvalá data se neztratí (Postgres drží záznamy výzev i podepsaná rozhodnutí zařízení).

### Flyway checksum mismatch při startu
Nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true` v gitops env, nech pod nastartovat, pak odeber. Nikdy needituj aplikovanou migraci.

### Starší image na novějším schématu
Po návratu ke staršímu image může databáze obsahovat migraci, kterou tento image nezná. `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true` v gitops env mu dovolí nastartovat a zachová novější řádek ve `flyway_schema_history`. Bez něj start skončí chybou validace; pokud je navíc nastaveno `QUARKUS_FLYWAY_REPAIR_AT_START=true`, repair místo toho označí řádek jako smazaný a další novější image migraci spustí znovu. Nastavení platí jen pro migrace novější než všechny migrace daného image: změněný checksum nebo chybějící starší migrace start dál zastaví. Nastavení nezaručuje, že starší kód novějšímu schématu vyhovuje: před návratem to ověř u každé migrace. Chování historie pokrývá `OlderImageFlywayHistoryIT`.


## Integrační testy a příznak service-account (fail closed)

OPA považuje každého volajícího, jehož token neprokazuje osobu, za service account (`input.principal.service_account`, fail closed). Prostá identita `@TestSecurity` nenese JWT, takže se počítá jako stroj a přichází o oprávnění vyhrazená lidem. Integrační testy, které vystupují jako skuteční zaměstnanci, proto přidávají lidské claimy přes `@OidcSecurity`. Proto modul testuje s `quarkus-test-security-oidc`.

Integrační testy OPA spouštějí image sidecaru uvedený v nasazení SCA a načítají OPA bundle z repozitáře. Gradle sleduje vybraný image i bundle jako vstupy testů. Změna samotného image aplikace SCA stále vybere modul v CI, ale při existenci přesného důvěryhodného záznamu nezneplatní výsledky v cache.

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
