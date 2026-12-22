# Provoz

## Build a test

```
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
./gradlew :openbank-statement-service:build                 # jedna služba
./gradlew :openbank-statement-service:test --offline        # testy (Testcontainers PG per JVM)
./gradlew detekt ktlintCheck koverVerify build              # lokální gate před PR
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

- Runtime stack je reaktivní (`io.smallrye.mutiny.Uni`), ne Kotlin suspend.
- Testy používají izolovaný PostgreSQL per testovací JVM přes Testcontainers (CI infra sweep #578); Kafka je in-memory (`smallrye-reactive-messaging-in-memory`). Lokální profil `*ApiIT`/`%test` cílí na `localhost:5432` databázi `openbank_statement_it`.
- Profil `%test` vypíná scheduler (`quarkus.scheduler.enabled=false`), aby integrační test explicitně řídil `dispatchScheduledBatch()` a nikdy nezávodil s aserce­mi (ADR-0050).

## Image a deploy

- **Vždy fast-jar, nikdy uber-jar** — build na hostu používá `-Dquarkus.package.jar.type=fast-jar` a `Dockerfile.deploy` COPYuje `quarkus-app/` na golden runtime. Generický build: `openbank-infra/scripts/build-push-service.sh openbank-statement-service` (nejdřív host-side `quarkusBuild`, nikdy in-Docker Gradle).
- Nasazováno přes GitOps (ArgoCD). Deployment je připnut na **`replicas: 1`** — to je nosné pro single-writer garanci outboxu (ADR-0050 N4).
- **Serverless tier (ADR-0057):** statement-service je batch/on-demand workload (měsíční cron + interaktivní rendery), přirozený kandidát na scale-to-zero / scale-down tier místo always-hot. Přesný tier potvrď ve FinOps klasifikátoru; není to latency-kritická money-path služba.

## Konfigurace (env)

| Proměnná | Účel | Výchozí |
|---|---|---|
| `POSTGRES_PASSWORD` | heslo DB | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `OIDC_CLIENT_SECRET` | OIDC příchozí + M2M client secret | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | URL Keycloak realmu | `http://localhost:8080/realms/openbank` |
| `TRANSACTION_SERVICE_URL` | čtení zaúčtovaných položek | `http://localhost:8102` |
| `BALANCE_SERVICE_URL` | koncový zůstatek pro rekonciliaci | `http://localhost:8105` |
| `ACCOUNT_SERVICE_URL` | info o kapsovém účtu | `http://localhost:8100` |
| `PARTY_SERVICE_URL` | jméno majitele | `http://localhost:8111` |
| `openbank.statement.close-cron` | cron měsíční uzávěrky | `0 30 2 1 * ?` |
| `openbank.statement.scheduled-close.enabled` | zapnout cron | `true` (app), v kódu výchozí false |
| `openbank.outbox.poll-interval` / `initial-delay` | tik dispatche outboxu | `5s` / `5s` |

## Porty a probes

- **App:** 8136. **Management:** 8085, root-path `/q` (health, metriky, docs).
- **Health:** SmallRye Health (`quarkus-smallrye-health`) na `/q/health` (`/live`, `/ready`).
- **Metriky:** Micrometer → Prometheus na `/q/metrics`; čítače kadence uzávěrek přes `CloseMetricsAdapter`.
- **Tracing:** OpenTelemetry OTLP → `http://localhost:4317` (konfigurovatelné), `service.name=openbank-statement-service`.
- **Docs:** Docs-as-Service na `/q/openbank/docs` (ADR-0019).
- **Bezpečnostní hlavičky** nastaveny globálně (CSP `default-src 'self'`, HSTS, X-Frame-Options DENY, nosniff atd.).

## SLO (navrhované)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Indikátor | Cíl |
|---|---|
| Latence renderu (camt.053/MT940/PDF) p99 | < 2 s (on-demand, vč. přehrání položek upstreamu) |
| Úspěšnost uzávěrky období (čistá rekonciliace) | ≥ 99,9 % kapes na kadenci |
| Zpoždění dispatche outboxu | < 30 s od uzávěrky do Kafky |
| Měsíční kadence uzávěrek | běží 1. v 02:30; zmeškané běhy se self-heal příští průchod |

## Runbooky

### Kapsa bez jediného zápisu se uzavře na nule (`openbank_statement_zero_balance_anchor_total`)
balance-service zakládá řádek zůstatku až při prvním zápisu. AKTIVNÍ kapsa, na které se nic nepohnulo, proto odpoví `404` s `code: BALANCE_ROW_ABSENT`. Uzávěrka čte právě tento kód jako účetní zůstatek nula, zvýší `openbank_statement_zero_balance_anchor_total{currency}` a stále vyžaduje, aby se položky období vynulovaly. Kapsa s položkami a bez řádku tak skončí jako RECONCILIATION. Holá `404` (neexistující nebo přejmenovaná cesta, nesoulad vlastníka, proxy) i každý jiný status zůstávají chybou UPSTREAM (#17802).

### Zápisy bez klientské transakce (`openbank_statement_unbacked_postings`)
Denní kontrola (`openbank.statement.unbacked-posting-check.*`, 04:15 Europe/Prague) porovná účetní zápisy každé kapsy s jejími transakcemi COMPLETED ve stejné měně. Zápisy čte do dneška minus 3 dny, transakce do dneška; zbývají tak dva dny rezervy na pozdní dokončení.
- `openbank_statement_unbacked_postings{currency}` drží počet zápisů bez transakce z posledního běhu. Label je ISO kód, jinak `invalid`.
- `openbank_statement_unbacked_check_pocket_errors` počítá kapsy, které nešlo přečíst. Registruje ji až první dokončená kontrola po startu, takže restartovaný pod nehlásí nulu, kterou nezměřil.
- Obě řady po restartu podu chybí do další kontroly (až den); alerty čtou `last_over_time(...[26h])`, takže přes restart dál hoří, a dokončená kontrola, která nic nenajde, publikuje 0 a alerty hned ukončí. Zhasnutý alert nedokazuje, že je zápis opraven: zápis starší než 35denní okno se přestane kontrolovat.
- Liveness (`statement-unbacked-posting-check`) se zaznamená jen tehdy, když se přečetla aspoň jedna kapsa a žádná neselhala.

Postup je v `docs/runbooks/0036-statement-posting-without-transaction.md` (#17802).

### Uzávěrka období selže s 409 (nesoulad rekonciliace)
Vypočtený koncový zůstatek (`opening ± zaúčtovaný čistý pohyb`) nesouhlasil s koncovým zůstatkem hlášeným balance-service. To je **záměrné** — žádný nekonzistentní výpis se nevydá. Vyšetři: (1) porovnej `delta` chyby uzávěrky; (2) zkontroluj nezaúčtované nebo opožděné transakce v transaction-service pro období; (3) ověř koncový zůstatek balance-service pro kapsu/datum; (4) jakmile zdrojová data souhlasí, spusť uzávěrku znovu (idempotentní). Selhání je zaznamenáno v `statement_close_failure` s `reason=RECONCILIATION`.

### Plánovaná uzávěrka neproběhla / nechala kapsy dlužné
Zkontroluj `GET /api/v1/statements/close-runs/latest` a `/close-runs`. Kadence je self-healing — příští průchod uzavře každý měsíc stále dlužný do předchozího měsíce. Vynucení nyní: `POST /api/v1/statements/close-runs` (operátor). Selhání per-kapsa prohlédni přes `/close-runs/{runId}/failures`.

### Řádek outboxu zaseknutý / DEAD
Opakovaná selhání publikace inkrementují `attempt_count`; při 10 je řádek zaparkován DEAD (vyloučen z dispatche) a zapsán WARN (`statement.outbox.dead`). Vyšetři Kafka konektivitu/topic; po vyřešení vyžaduje DEAD řádek manuální zásah pro re-queue (záměrně se neopakuje automaticky).

### Registr účtů prázdný / plánovaná uzávěrka nic neenumeruje
Registr se doplní z topicu `openbank.accounts.account.created` s `auto.offset.reset=earliest` při prvním nasazení. Pokud je prázdný, ověř, že consumer group `openbank-statement-service` konzumuje a account-service emituje; resetuj offset konzumenta na earliest, pokud je třeba re-doplnění.

### Flyway checksum mismatch při startu
Nastav `QUARKUS_FLYWAY_REPAIR_AT_START=true` v GitOps env, nech usadit, pak odeber. Nikdy nepřepisuj aplikovanou migraci.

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

## Rekonsiliace měnových směn

Při směně v rámci jednoho účtu výpis použije zaúčtovanou částku a směr strany odpovídající měně kapsy. Nejdřív nasaďte transaction-service s volitelným polem `exchangeLegs` a potom statement-service. Při ověření opravné uzávěrky porovnejte výpisy obou kapes s nezávisle hlášenými účetními zůstatky.

Denní kontrola zápisů bez klientské transakce také hledá transakci podle strany směny odpovídající měně účetního zápisu.
