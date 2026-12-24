# Operations

## Build & test

```
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
./gradlew :openbank-statement-service:build                 # one service
./gradlew :openbank-statement-service:test --offline        # tests (Testcontainers PG per JVM)
./gradlew detekt ktlintCheck koverVerify build              # local pre-PR gate
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

- The runtime stack is reactive (`io.smallrye.mutiny.Uni`), not Kotlin suspend.
- Tests use an isolated PostgreSQL per test JVM via Testcontainers (CI infra sweep #578); Kafka is in-memory (`smallrye-reactive-messaging-in-memory`). Local `*ApiIT`/`%test` profile hits `localhost:5432` database `openbank_statement_it`.
- The `%test` profile disables the scheduler (`quarkus.scheduler.enabled=false`) so the integration test drives `dispatchScheduledBatch()` explicitly and never races assertions (ADR-0050).

## Image & deploy

- **Always fast-jar, never uber-jar** — the host-side build uses `-Dquarkus.package.jar.type=fast-jar` and `Dockerfile.deploy` COPYs `quarkus-app/` onto the golden runtime. Generic build: `openbank-infra/scripts/build-push-service.sh openbank-statement-service` (host-side `quarkusBuild` first, never in-Docker Gradle).
- Deployed via GitOps (ArgoCD). The Deployment is pinned to **`replicas: 1`** — this is load-bearing for the single-writer outbox guarantee (ADR-0050 N4).
- **Serverless tier (ADR-0057):** statement-service is a batch/on-demand workload (monthly cron + interactive renders), a natural candidate for a scale-to-zero / scale-down tier rather than always-hot. Confirm the exact tier in the FinOps classifier; not a latency-critical money-path service.

## Configuration (env)

| Var | Purpose | Default |
|---|---|---|
| `POSTGRES_PASSWORD` | DB password | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `OIDC_CLIENT_SECRET` | OIDC inbound + M2M client secret | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | Keycloak realm URL | `http://localhost:8080/realms/openbank` |
| `TRANSACTION_SERVICE_URL` | booked-entry reads | `http://localhost:8102` |
| `BALANCE_SERVICE_URL` | reconciliation closing balance | `http://localhost:8105` |
| `ACCOUNT_SERVICE_URL` | pocket account info | `http://localhost:8100` |
| `PARTY_SERVICE_URL` | holder name | `http://localhost:8111` |
| `openbank.statement.close-cron` | monthly close cron | `0 30 2 1 * ?` |
| `openbank.statement.scheduled-close.enabled` | enable the cron | `true` (app), default-false in code |
| `openbank.outbox.poll-interval` / `initial-delay` | outbox dispatch tick | `5s` / `5s` |

## Ports & probes

- **App:** 8136. **Management:** 8085, root-path `/q` (health, metrics, docs).
- **Health:** SmallRye Health (`quarkus-smallrye-health`) at `/q/health` (`/live`, `/ready`).
- **Metrics:** Micrometer → Prometheus at `/q/metrics`; close-cadence counters via `CloseMetricsAdapter`.
- **Tracing:** OpenTelemetry OTLP → `http://localhost:4317` (configurable), `service.name=openbank-statement-service`.
- **Docs:** Docs-as-Service at `/q/openbank/docs` (ADR-0019).
- **Security headers** set globally (CSP `default-src 'self'`, HSTS, X-Frame-Options DENY, nosniff, etc.).

## SLO (proposed)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Indicator | Target |
|---|---|
| Render (camt.053/MT940/PDF) latency p99 | < 2 s (on-demand, includes upstream entry replay) |
| Period-close success rate (clean reconcile) | ≥ 99.9% of pockets per cadence |
| Outbox dispatch lag | < 30 s from close to Kafka |
| Monthly close cadence | runs on the 1st 02:30; missed runs self-heal next pass |

## Runbooks

### Postings without a customer-facing transaction (`openbank_statement_unbacked_postings`)
A daily sweep (`openbank.statement.unbacked-posting-check.*`, 04:15 Europe/Prague) compares each pocket's ledger postings with its COMPLETED same-currency transactions. Postings are read up to today minus 3 days; transactions are read up to today, which leaves a two-day grace for late completion.
- `openbank_statement_unbacked_postings{currency}` holds the last sweep's count of unbacked postings. Its label is an ISO code, or `invalid`.
- `openbank_statement_unbacked_check_pocket_errors` counts the pockets that could not be read. It is registered by the first completed sweep after a start, so a restarted pod does not report a 0 it has not measured.
- Both series are absent after a pod restart until the next sweep (up to a day); the alerts read `last_over_time(...[26h])` so they keep firing across the restart, and a completed sweep that finds nothing publishes 0 and resolves them at once. A cleared alert is not proof the orphan is fixed: a posting older than the 35-day lookback stops being checked.
- Liveness (`statement-unbacked-posting-check`) is recorded only when at least one pocket was read and none failed.

The full procedure is in `docs/runbooks/0036-statement-posting-without-transaction.md` (#17802).

### Period-close fails with 409 (reconciliation mismatch)
The computed closing (`opening ± booked net movement`) disagreed with balance-service's reported closing. This is **by design** — no inconsistent statement is issued. Investigate: (1) compare the close error `delta`; (2) check for un-booked or late transactions in transaction-service for the period; (3) confirm balance-service's closing for the pocket/date; (4) once the source data agrees, re-run the close (idempotent). The failure is recorded in `statement_close_failure` with `reason=RECONCILIATION`.

### Never-posted pocket closes at zero (`openbank_statement_zero_balance_anchor_total`)
balance-service creates a pocket's balance row on its first posting. An ACTIVE pocket that has never moved therefore answers `404` with `code: BALANCE_ROW_ABSENT`. The close reads exactly that code as a booked balance of zero, increments `openbank_statement_zero_balance_anchor_total{currency}`, and still requires the window's entries to net to zero, so a pocket with entries and no row fails as RECONCILIATION. A bare `404` (unregistered or renamed route, ownership mismatch, proxy) or any other status stays an UPSTREAM failure (#17802).

### Scheduled close did not run / left pockets owed
Check `GET /api/v1/statements/close-runs/latest` and `/close-runs`. The cadence is self-healing — the next pass closes every month still owed through the prior month. To force it now: `POST /api/v1/statements/close-runs` (operator). Inspect per-pocket failures via `/close-runs/{runId}/failures`.

### Outbox row stuck / DEAD
Repeated publish failures increment `attempt_count`; at 10 the row is parked DEAD (excluded from dispatch) and a WARN is logged (`statement.outbox.dead`). Investigate Kafka connectivity/topic; once resolved, a DEAD row requires manual intervention to re-queue (it is intentionally not auto-retried).

### Account registry empty / scheduled close enumerates nothing
The registry back-fills from the `openbank.accounts.account.created` topic with `auto.offset.reset=earliest` on first deploy. If empty, verify the consumer group `openbank-statement-service` is consuming and account-service is emitting; re-set the consumer offset to earliest if a re-back-fill is needed.

### Flyway checksum mismatch on startup
Set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the GitOps env, let it settle, then remove. Never rewrite an applied migration.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Reconciling currency exchanges

For a same-account exchange, the statement uses the booked amount and direction of the leg matching its pocket currency. Deploy transaction-service with the optional `exchangeLegs` response first, then statement-service. When checking catch-up, compare both pocket statements with the independently reported booked balances.

The unbacked-posting sweep also checks the matching exchange leg when looking for the transaction that backs each journal posting.
