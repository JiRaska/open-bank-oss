# Operations

## Build & run

```bash
# Build (fast-jar)
JAVA_HOME=$(/usr/libexec/java_home -v 25) ./gradlew :openbank-anacredit-service:quarkusBuild

# Dev mode (live reload)
./gradlew :openbank-anacredit-service:quarkusDev

# Tests (domain tests are pure JUnit; AnaCreditResourceTest is @QuarkusTest)
JAVA_HOME=$(/usr/libexec/java_home -v 25) ./gradlew :openbank-anacredit-service:test --offline
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

Image builds use **fast-jar** (`-Dquarkus.package.jar.type=fast-jar`); Dockerfile.deploy COPYs `quarkus-app/` onto the golden runtime. Generic build: `openbank-infra/scripts/build-push-service.sh anacredit-service`.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/anacredit/exposures` | 8137 | register / list exposures |
| `/api/v1/anacredit/returns/{referenceDate}` | 8137 | render the AnaCredit return |
| `/api/v1/info` | 8137 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8137 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8137 | OpenAPI spec |
| `/api/docs` | 8137 | Swagger UI |
| `/q/health` | 8137 | liveness + readiness (SmallRye Health) |

App and management share port **8137** (no separate management port configured).

## Configuration

From `application.yaml` (ADR-0037 v2 adds a PostgreSQL datasource + Flyway; no Kafka / Redis):

| Setting | Value | Purpose |
|---|---|---|
| `quarkus.http.port` | `8137` | app + management port |
| `quarkus.http.cors.origins` | `http://localhost:3000,http://openbank-admin-ui:3000` | admin UI origin allow-list |
| security headers | `X-Content-Type-Options`, `X-Frame-Options: DENY`, CSP `default-src 'self'`, HSTS, etc. | hardened response headers |
| `quarkus.datasource.reactive.url` / `.jdbc.url` | `openbank_anacredit` (localhost default) | reactive Panache app traffic / Flyway migrations |
| `quarkus.flyway.migrate-at-start` | `true` | schema applied on boot |
| `quarkus.swagger-ui.path` | `/api/docs` | Swagger UI |
| `quarkus.smallrye-openapi.path` | `/q/openapi` | OpenAPI document |

Auth (Keycloak OIDC issuer, realm) and the datasource credentials are supplied by the deployment environment, not hard-coded in `application.yaml`.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — service ready to serve. As of ADR-0037 v2, readiness now depends on the reactive Postgres connection pool being reachable (SmallRye Health's built-in datasource check).

## FinOps workload tier (ADR-0057)

| Axis | Assessment |
|---|---|
| Money-path / mandated-continuous? | **No** — not in `rules.yaml: money_path_services`; derive-only |
| Trigger | synchronous HTTP request/response (no resident listener, no Kafka consumer) |
| Traffic shape | rare / bursty — exposures fed and returns rendered around monthly reference dates |
| Cold-start tolerance | high — regulatory rendering is not latency-critical |

⇒ **Tier T1 — HTTP → 0** (scale from/to zero on inbound HTTP via the KEDA HTTP add-on). Idle compute cost ≈ 0; the `openbank_anacredit` Postgres instance itself is now a small always-on cost line (previously zero under the in-memory v1 store) — exposures registered before a scale-to-zero event now **survive** the next cold start (this is the whole point of ADR-0037 v2). Cold start additionally needs a live reactive-pool connection before readiness passes. The tier is *derived from measured traffic*, not hand-assigned (ADR-0057), so this is the recommended classification, subject to the declared-vs-measured CI gate.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Note |
|---|---|---|
| Availability | best-effort (T1, not T0) | scale-to-zero tolerated; no continuous-service mandate |
| Latency p95 (render return) | < 200 ms warm | reactive Panache query over `credit_exposures` (indexed on `debtor_id`) |
| Cold-start | within HTTP add-on budget | Quarkus fast-jar starts in tens to hundreds of ms; add Postgres pool handshake |
| Error rate | < 0.1% 5xx | unexpected errors carry a correlation id via libs |

## Runbooks

### Return looks empty / under-reports after a deploy

1. Exposures are now durable (ADR-0037 v2) — a pod restart alone should **not** lose them. If the return is empty, first confirm the Flyway migration actually applied: `SELECT * FROM flyway_schema_history;` should show `V2__create_credit_exposures` as `success`.
2. If the migration is missing or the table is genuinely empty, re-run the exposure feed (re-POST exposures) before rendering the return.
3. Verify with `GET /api/v1/anacredit/exposures` that the expected instruments are present.

### Instrument unexpectedly excluded

1. Render the return and read its `exclusions` trail — every drop has a `reason`.
2. `HOUSEHOLD_OUT_OF_SCOPE` ⇒ `debtorType` is `NATURAL_PERSON` (correct: AnaCredit is legal-entity only).
3. `BELOW_THRESHOLD` ⇒ the debtor's **aggregated** `committedAmountEur` across all instruments is `< €25 000`; check the EUR amount supplied (FX sourcing is the caller's job).
4. `NO_EXPOSURE` ⇒ both committed and drawn are zero.

### 403 on every call

The resource requires one of `ROLE_OPERATOR / ROLE_ADMIN / ROLE_AUDITOR / ROLE_COMPLIANCE / ROLE_API`. Check the token's realm roles.

## Tech-stack version matrix

| Component | Version |
|---|---|
| Kotlin | 2.x (platform `libs.versions.toml`) |
| Quarkus | 3.x (enforced BOM) |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| Jackson | via Quarkus BOM (`jackson-module-kotlin`, `jackson-datatype-jsr310`) |

Exact pinned versions are auto-generated from `libs.versions.toml` at build and surfaced in the `/api/v1/info` payload.

## Deploy / release

- Per-service path-scoped CI builds only when files under `openbank-anacredit-service/src/main/**` change.
- `version.txt` is owned by **release-please** (per-service component); feature/fix PRs do not hand-edit it.
- The OpenAPI contract version (`openapi.yaml:info.version`) is the separate API-contract axis (ADR-0048) and is verified by `AnaCreditContractTest`.
- CD: ArgoCD picks up the new image tag from the gitops manifest bump.

## Observability

The service includes the `quarkus-opentelemetry` runtime extension to instrument HTTP
requests and reactive Postgres operations. `AnaCreditTraceContractIT` uses a test-only
span recorder and verifies that `POST /api/v1/anacredit/exposures` and its
`INSERT credit_exposures` operation share a trace id.

The deployment must configure the intended OTLP exporter endpoint and collector route.
This local trace contract proves HTTP/SQL correlation; it does not prove export to a
collector, delivery to Tempo, or retention in a deployed environment. Verify those
separately before relying on exported traces for operational investigation.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Lending lifecycle evidence (#9890)

The existing lending consumer stores version 1 `loan.exposure_fact` events in
`loan_exposure_facts`. The raw event is stored as JSONB with its event ID, lending source
reference, loan ID and effective instant. Exact replays are accepted, including after out-of-order
delivery. Conflicting payloads or reused identities use the existing consumer dead-letter route.
Deploy the AnaCredit consumer before publishing lending facts. A prior consumer version
acknowledges unfamiliar event types, which advances its offsets. Keep the additive V3 table on
application rollback and reconcile any consumer downtime or older-version window against the
retained lending events before using the facts for reporting.

The facts are the control of the monthly capture below; they are not its source, because a loan
disbursed before the facts existed has none.

## Monthly loan-book capture (#9890)

On each of the first ten days of a month, at 09:30 Prague time, the service captures lending's loan
book as of the last day of the previous month. `POST /api/v1/anacredit/loan-captures/{referenceDate}`
does the same on demand, for operators only.

| What | Source |
|---|---|
| principal, arrears, disbursement date | lending's loan book as of the date |
| default status | the IFRS 9 stage lending's provisioning cycle recorded for that very day (stage 3 is a default); a loan paid out on the day itself is not in default |
| debtor type | party register; companies and trusts are legal entities, sole traders are not |
| EUR commitment | the CNB fixing of the last Czech working day on or before the date |
| loans that left the book or were rescheduled since | `loan_exposure_facts` |

A complete capture is final, also when two run at once. An incomplete one is kept and captured again as
a new version. The facts are checked again whenever a return is built, so a late one still shows. A missing
value is never filled in: the loan is listed in `loanCoverage.unresolved` with what is missing. For a
household loan only its identifiers are stored.

| `missing` | What to do |
|---|---|
| `DEBTOR_TYPE` | correct the party in party-service |
| `COMMITMENT_EUR` | ingest the CNB fixing of that day in fx-service |
| `DEFAULT_STATUS` | lending's provisioning did not cover the loan that day and does not assess a past day; report the loan from lending's records |
| `LOAN_BOOK_POSITION` | the loan was open on the date but ended since, or it has no schedule, so lending cannot state its position; report it from lending's records |
| `RESCHEDULED` | the loan was rescheduled between the date and the capture, so the book shows the new schedule; report it from lending's records |
| `DEBTOR_COMMITMENT` | another loan of the same debtor is unresolved, so the EUR 25,000 test cannot be made; resolve that loan |
| `LIFECYCLE_CONFLICT` | lending's facts end the loan before the date but its book still holds it; compare both in lending |

After a correction repeat the capture. The alert `AnaCreditLoanBookNotCaptured` fires after a daily run
that failed or left loans unresolved, until the next complete run but at most for 37 hours. A manual capture
does not clear it, and after the tenth of the month it ends although the month may still be incomplete. `openbank_anacredit_loan_book_captures_total{outcome="incomplete"}` counts
incomplete captures. The workflow heartbeat is `anacredit-loan-book-capture`.

Limits: the ECB's guidance converts at the ECB euro reference rate, but the platform ingests only the CNB
fixing, so a debtor very close to the threshold can fall on the other side of it. Accrued and past-due interest is not part of the outstanding amount, a loan written off before
the capture is unresolved, and nothing is sent to the CNB.

`OPENBANK_ANACREDIT_LOAN_BOOK_FACTS_SINCE` is the day from which the facts are known to be complete. An
earlier month is refused: a loan that ended before it left no trace. It has no default.

Switch: `OPENBANK_ANACREDIT_LOAN_BOOK_ENABLED` (off by default). When off, `loanCoverage.status` of a
month without a capture is `NOT_CAPTURED`.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Trace sampling

Head sampling is `parentbased_traceidratio` with the ratio read from
`OTEL_TRACES_SAMPLER_ARG` (set to 0.1 in the gitops env; 0.1 when unset), so about one
new root trace in ten is exported; a request that arrives with a sampled `traceparent`
stays sampled (#17923, ADR-0077). Alerts and SLOs read the Micrometer HTTP metrics,
which count every request regardless of sampling. Tests always record every span:
`openbank-libs-testing` pins `always_on` for the `test` profile.
