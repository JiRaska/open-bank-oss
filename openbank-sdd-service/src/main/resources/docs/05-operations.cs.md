# Provoz

## Build & běh

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)

# Unit + integrační testy
./gradlew :openbank-sdd-service:test

# Fast-jar build (nikdy uber-jar — viz GitOps pravidla v CLAUDE.md)
./gradlew :openbank-sdd-service:quarkusBuild

# Dev mód (live reload; OIDC + scheduler vyladěny dle %dev profilu)
./gradlew :openbank-sdd-service:quarkusDev
```

Runtime je reaktivní (`io.smallrye.mutiny.Uni`), nikoli Kotlin `suspend`.

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Endpointy a porty

| Cesta | Port | Účel |
|---|---|---|
| `/api/v1/sdd/...` | 8129 | byznys REST API |
| `/api/docs` | 8129 | Swagger UI |
| `/api/v1/info` | 8129 | ServiceInfoResource (build metadata) — z `openbank-libs` |
| `/q/openbank/docs` | 8086 | **Docs-as-Service** (tato dokumentace) |
| `/q/openapi` | 8129 | OpenAPI spec |
| `/q/health` | 8086 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8086 | Prometheus (Micrometer) |

**Management rozhraní** je zapnuto na samostatném portu: `management.port: 8086`, `root-path: /q`. Aplikační HTTP port je **8129**.

## Konfigurace

| Nastavení | Default | Účel |
|---|---|---|
| `quarkus.http.port` | `8129` | aplikační port |
| `quarkus.management.port` | `8086` | management (health/metrics/docs) port |
| datasource reaktivní URL | `postgresql://localhost:5432/openbank_sdd` | PostgreSQL |
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | heslo DB — **MUSÍ být přepsáno v prod (Vault, ADR-0017)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | OIDC client secret — **MUSÍ být přepsán v prod** |
| `quarkus.oidc.auth-server-url` | `http://localhost:8080/realms/openbank` | Keycloak issuer |
| Kafka topic (`sdd-events-out`) | `openbank.sdd.event` | cíl publish outboxu |
| `openbank.outbox.poll-interval` | `5s` | tik dispatcheru (rovněž natvrdo `@Scheduled(every = "5s")`) |
| `openbank.sdd.expiry-cron` | `0 15 3 * * ?` | rozvrh sweepu idle-expiry |
| `openbank.sdd.expiry.enabled` | `false` | vypínač sweepu idle-expiry; v kódu `false`, zapíná se per prostředí přes `OPENBANK_SDD_EXPIRY_ENABLED` v GitOps manifestu |

Placeholdery jsou jen pro dev; produkce musí vstříknout reálné secrety přes Vault (ADR-0017). Logy jsou v defaultním profilu JSON.

## Workload tier (ADR-0057)

`openbank-sdd-service` **není** money-path služba a **není** regulátorem nařízená always-on služba, takže nevyžaduje T0 (always-on) floor. Je to synchronní request/response HTTP služba s dispatcherem transakčního outboxu:

- Dispatcher outboxu je **jediný zapisovatel** — `concurrentExecution = SKIP` plus Deployment pinnutý na **`replicas: 1`** (ADR-0050 N4). Jakékoli rozhodnutí o scale-to-zero / autoscalingu musí zachovat garanci jediného zapisovatele (`FOR UPDATE SKIP LOCKED` claim je evidované zlepšení před povolením multi-writeru).
- Dle ADR-0057 je **default pro novou službu nejnižší tier, který její trigger dovolí**; přesný tier odvozuje FinOps klasifikátor z naměřeného provozu, neurčuje se ručně zde. (TBD — potvrdit přiřazený tier ve výstupu gitops/klasifikátoru.)

## Health probes

- **Liveness:** `/q/health/live` — běží JVM + ArC.
- **Readiness:** `/q/health/ready` — konektivita datasource + Kafka producer.

`scheduler.enabled` je pod `%test` false, takže integrační test řídí dispatch outboxu explicitně a nezávodí s asserty (ADR-0050).

## SLO (cíle)

_Toto jsou cílové návrhové SLO pro produkčně tvarované nasazení — v jednouzlovém sandboxu nejsou měřené, garantované ani plněné._


| Metrika | Cíl | Měření |
|---|---|---|
| Dostupnost | 99,9 % | Prometheus `up{service="openbank-sdd-service"}` |
| Latence p95 (authorise / lifecycle) | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Zpoždění outboxu | < 10 s | stáří nejstaršího řádku `PENDING`/`FAILED` |
| Chybovost | < 0,1 % 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooky

### Roste zpoždění outboxu

1. Spočítej backlog: `SELECT status, count(*) FROM sdd_outbox GROUP BY status;`
2. Hledej `DEAD` řádky (poison): `SELECT event_id, event_type, attempt_count, last_error FROM sdd_outbox WHERE status='DEAD';` — ty jsou zaparkované na `MAX_ATTEMPTS` (10) a nikdy se znovu nedispatchují. Prozkoumej `last_error`; ručně znovu zařaď až po opravě příčiny (`status='PENDING'`, `attempt_count=0`).
3. Zkontroluj dosažitelnost Kafky a logy dispatcheru `sdd-service` (`grep SddOutboxDispatcher`); mohl se rozepnout circuit breaker.
4. Ověř, že běží právě jedna replika (`replicas: 1`) — více zapisovatelů by dvojitě publikovalo.

### Volající hlásí nelegální přechod (409)

Symptom: `409 Conflict`, tělo `Illegal mandate transition`. Příčina: volající se pokusil o operaci, kterou stavový automat zakazuje (např. confirm už-ACTIVE mandátu, suspend už SUSPENDED, amend terminálního/pending mandátu). Akce: `GET /mandates/{id}` pro načtení aktuálního `status`; klient by se podle něj měl větvit.

### Sweep idle-expiry

Sweep `MandateExpiryScheduler` označí mandáty `ACTIVE`/`SUSPENDED` nečinné ≥36 měsíců jako `EXPIRED` podle `openbank.sdd.expiry-cron`. Výchozí hodnota `openbank.sdd.expiry.enabled` v kódu je `false`; každé prostředí ho zapíná přes `OPENBANK_SDD_EXPIRY_ENABLED: "true"` v `openbank-infra/gitops/components/sdd/sdd-service.yaml`. **Vypínač:** nastav tuto proměnnou na `"false"` (změna manifestu, bez revertu kódu); již expirované mandáty zůstanou `EXPIRED`.

- Každý mandát se expiruje ve vlastní transakci, která zároveň zapíše do outboxu událost `sdd.mandate.expired.v1` (stejná obálka jako ostatní události `sdd.mandate.*.v1`), takže downstream konzumenti se o každé expiraci dozvědí.
- Jeden selhávající mandát se zaloguje a započítá a sweep pokračuje se zbytkem; mandát zůstane živý a zkusí se znovu při dalším běhu.
- Metriky: `openbank.sdd.mandate.expiry.expired` a `openbank.sdd.mandate.expiry.failed` (čítače) plus workflow liveness `sdd-mandate-expiry`. Alertuj na nenulový podíl `failed`.
- Čistá datová aritmetika (`MandateLifecycle.isIdle`) je jednotkově testovaná nezávisle na cronu; `MandateExpirySchedulerVertxContextIT` spouští skutečný cron.

## Deploy / release

- Per-service CI staví fast-jar a kontejnerový image (host-side `quarkusBuild`, ne in-Docker Gradle — viz GitOps pravidla v CLAUDE.md).
- **Release** je automatický přes release-please z Conventional Commits (scope `sdd`). Needituj ručně `version.txt` / `CHANGELOG.md`. `version.txt` je aktuálně `0.2.0`; `quarkus.application.version` v `application.yaml` je `0.1.1` (známý drift — sjednotí je skill `bump` při příští změně).
- **Flyway** běží při startu (`migrate-at-start: true`); `validate-on-migrate` je vypnuté a opakování připojení je nakonfigurováno kvůli pořadí cold-startu vůči DB.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Zaúčtování inkasního debetu

Konzument inkasního debetu zaúčtovává debet přes sdílenou fasádu `TransactionClient` z generovaného modulu `openbank-client-transaction` (ADR-0319). Za odepsané se považuje jen čitelná transakce ve stavu COMPLETED; jakýkoli jiný stav 2xx (FAILED, probíhá, nečitelné tělo) se vyhodí jako nejistě dokončený a zopakuje se se stejným idempotentním klíčem. Odpověď 409 je idempotentní úspěch, kromě `IDEMPOTENCY_KEY_REUSED` (klíč drží jiný požadavek): ta se bere jako odmítnutí a událost končí v DLQ. Odmítnutí (400/422) vyhodí `SddDebitFailedException`, takže událost skončí v DLQ. Jakákoli jiná odpověď nebo ztracené spojení se vyhodí a zopakuje se se stejným idempotentním klíčem. Konfigurace se nezměnila.

Před logováním opakovaných pokusů se u výjimek nejistého dokončení zachová pouze řízený stav a odstraní se příčiny dekódování těla, které mohou obsahovat odpověď poskytovatele. Počty pokusů a původní idempotentní klíče se nemění. Ostatní logování výjimek a sdílený logger zavírání odpovědi nejsou součástí této omezené záruky.

## Minimální pokrytí testy

`koverVerify` vynucuje minimální řádkové pokrytí 40 %, základ pro money-path služby v `rules.yaml: coverage.money_path_floor` (zvýšeno z 38 v #13144). Naměřené pokrytí k 31. 10. 2026 bylo 78.8% (472/599 lines). Hranici lze jen zvyšovat.

## Identita API na mTLS listeneru

V produkci `/api/*` přijímá pouze bearer autentizaci, a to na prostém HTTP listeneru i na mTLS listeneru s ověřením klienta, a vyžaduje přihlášeného volajícího. Důvěryhodný klientský certifikát je na mTLS listeneru podmínkou TLS spojení, ale slouží jen k autentizaci transportu: nenahrazuje OIDC bearer token volajícího, takže certifikát bez beareru dostane HTTP 401. `GET /api/v1/info` a `GET /api/v1/config` zůstávají veřejná metadata. Role endpointu a OPA nadále rozhodují, co smí přihlášený volající dělat. `SddListenerAuthParityIT` používá produkční podobu listenerů a přes skutečné HTTP ověřuje, že požadavek pouze s certifikátem dostane 401.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.
