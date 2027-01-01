# Operations

## Build & run

```bash
# Build (locally, fast-jar — never uber-jar)
./gradlew :openbank-fx-service:quarkusBuild

# Run dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-fx-service:quarkusDev

# Generic image build/push (host-side build, not in-Docker Gradle)
openbank-infra/scripts/build-push-service.sh fx-service
```

The local pre-PR gate: `./gradlew detekt ktlintCheck koverVerify build`. Kover line floor is **40%** (money-path baseline per `rules.yaml`; aspirational target 70%).

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/fx/...` | 8119 | business REST API |
| `/api/v1/fx/cnb/...` | 8119 | ČNB fixing ingest/read |
| `/api/v1/info` | 8119 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8119 | Swagger UI |
| `/q/openapi` | 8119 | OpenAPI spec |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation, management port) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management interface is enabled on **port 8085**, root-path `/q` (`quarkus.management`). SmallRye Health, Micrometer/Prometheus and OpenTelemetry (OTLP → `:4317`) are wired in.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **must be overridden in prod via Vault (ADR 0017)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `CNB_FEED_URL` | `https://www.cnb.cz/.../denni_kurz.txt` | ČNB fixing feed |
| `CNB_CURRENCIES` | `EUR,USD,GBP` | currencies ingested from the ČNB fixing |
| `SANCTIONS_SERVICE_URL` | `http://localhost:8123` | sanctions screening |
| `AML_SERVICE_URL` | `http://localhost:8117` | AML case store |

Datasource: `postgresql://localhost:5432/openbank_fx`. Kafka bootstrap: `localhost:29092`. OIDC issuer: `http://localhost:8080/realms/openbank`, client `openbank-services`. OIDC is **disabled** in `%dev` and `%test`. Rate limit: `openbank.rate-limit` (max 200 concurrent requests). Outbox poll: 5s. Security response headers (HSTS, CSP `default-src 'self'`, X-Frame-Options DENY, etc.) are set in `application.yaml`.

## Serverless tier (ADR-0057)

`fx-service` is a **money-path** service (`rules.yaml: money_path_services`). The `POST /convert` call is a **synchronous money hop** with a synchronous downstream screening call, so cold-start latency is unacceptable → **Tier T0 — Always-on** (`minReplicas ≥ 1`, never scales to zero), with a PodDisruptionBudget for voluntary-disruption cover. Demoting it below T0 requires the ADR-0030 threat model + 2 approvals (T0 is "sacred" for money-path).

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC. Pod restart on failure.
- **Readiness:** `/q/health/ready` (port 8085) — DB pool + Kafka producer + downstream client config.

Flyway has `connect-retries: 10` / `connect-retries-interval: 2S` so the pod tolerates a DB not-yet-ready at boot.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | `up{service="openbank-fx-service"}` |
| Latency p95 GET rate | < 100 ms | `http_server_requests_seconds` |
| Latency p95 POST convert | < 500 ms | includes synchronous sanctions screen |
| Outbox lag | < 30 s | PENDING-row age (5s poll, batch 25) |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Conversions stuck in PENDING

PENDING means screening said REVIEW or the sanctions service was unavailable.
1. Check sanctions-service health: `curl $SANCTIONS_SERVICE_URL/q/health/ready`.
2. Check fx-service logs for `SCREENING_UNAVAILABLE` / `AML_HOLD`.
3. An AML case should exist in `aml-service` for each PENDING conversion — resolution is via the AML case lifecycle, not by re-POSTing convert (idempotency key would just return the PENDING record).

### Outbox lag growing

1. `SELECT count(*) FROM fx_outbox WHERE status='PENDING'`.
2. Check Kafka reachability and the dispatcher's circuit breaker state in logs (`FxOutboxDispatcher`).
3. Inspect `last_error` on stuck rows. The dispatcher retries automatically on each 5s poll.

### ČNB fixing missing for today

1. Did the 14:40 Europe/Prague cron run? `kubectl logs -l app=openbank-fx-service | grep "ČNB fixing"`.
   Each pod also runs the same ingestion once about 30 s after boot (`openbank.cnb.initial-delay`, repeating every `openbank.cnb.startup-every`, default 24h; `"off"` in tests). Ingestion is idempotent per business day, so a pod started after 14:40 fetches the day's fixing and records a workflow success instead of reporting `openbank_workflow_success_recorded == 0` until the next day's cron.
2. Backfill manually (idempotent): `POST /api/v1/fx/cnb/ingest?date=YYYY-MM-DD` with `ROLE_OPERATOR`.
3. Verify: `GET /api/v1/fx/cnb/rates/EUR`.

### No valid SPOT rate / rate expired

`POST /convert` fails when no valid SPOT rate exists for the pair (the seed rates have a 1-day validity). Ensure a fresh internal/ECB SPOT rate exists for the pair; the ČNB fixing is `INDICATIVE` and is **not** used for conversion settlement.

## Deploy / release

- Per-service CI builds only on changed paths; `version.txt` is owned by **release-please** (do not hand-bump in a feature/fix PR).
- `openapi.yaml:info.version` is a separate axis (ADR-0048) classified from the OpenAPI diff.
- GitOps: ArgoCD picks up the new image tag; for image-tag merge conflicts take `--ours` (freshly-built), never blind `--theirs`.

## AML service mTLS in production

The production AML REST client uses the named `aml-authority` TLS configuration and the AML service's client-authenticated listener on port 8443. The deployment supplies a client certificate and the private CA trust bundle; TLS 1.3 is required. If AML calls fail after rollout, check the client certificate and CA mount, the production REST-client URL, and the network policy path to that listener together. Local development and tests continue to use their HTTP fixtures; a passing local HTTP test alone does not prove the deployed TLS handshake.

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

## Independent review of a pending request

**Scope.** `fx.convert`.

Verify the two currencies, amounts, conversion direction and applicable rate. Check quote validity again at execution.

Use `/api/v1/fx/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `fx.approval.read` and
PATCH with `fx.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.fxDisposition` prepares the vote. Its staff session
   needs an operator or admin seat, `agent:view`, `agent:execute`,
   `operator-approvals:decide` and the service role. During human review,
   the checker inspects the evidence, retypes the approval
   UUID and confirms once in the stepped-up console (ADR-0224 D7).
3. PATCH binds an explicit Boolean `approve` to the exact `requestFingerprint`,
   `action` and `createdAt` from GET. The service records one terminal vote
   and repeats the identity checks. After `APPROVED`, only the original maker
   may retry the identical command with `X-Approval-Id` and its usual signing,
   SCA, authorization and idempotency checks where applicable. `REJECTED` ends this proposal.

For 401/403 check authentication, authority and independence. For 404/409
refresh the service queue. After a timeout, reconcile the approval record and
request ID before acting again. Keep evidence and fingerprints out of logs.

**Runtime check.** With `AUTHZ_FOUR_EYES_NATIVE=true` (the runtime default), staff commands
in scope require a positive authorization decision, strong authentication and two distinct
people. A `202` response contains `status: PENDING_APPROVAL` and `approvalId`.
Keep the request unchanged. After an independent vote, submit the same command under the
original staff identity with `X-Approval-Id: <approvalId>`. Preserve the original idempotency
key where applicable. Confirm the final business status before any further attempt.
The service-wide `AUTHZ_FOUR_EYES_ENFORCE` setting governs the other actions.
Verify the store, queue, self-review denial, independent vote and single-use retry after rollout.
