# Operations

## Build & run

```bash
# Build (locally, fast-jar)
./gradlew :openbank-consent-service:quarkusBuild

# Run dev mode (live reload, OIDC disabled)
./gradlew :openbank-consent-service:quarkusDev

# Image: built by .github/workflows/Dockerfile.deploy from a host-side fast-jar (no per-service Dockerfile)
./gradlew :openbank-consent-service:quarkusBuild -Dquarkus.package.jar.type=fast-jar
```

Runtime entrypoint uses ZGC: `java -XX:+UseZGC -jar /app/quarkus-run.jar` on `openbank-golden-runtime` (Temurin 25 jlink + CDS on distroless/cc), non-root user (uid 100 / gid 101).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/consents/...` | 8106 | business REST API |
| `/api/v1/info` | 8106 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8106 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness (management port) |
| `/q/metrics` | 8085 | Prometheus (management port) |

The management interface is enabled on a **separate port 8085** (`quarkus.management.port`, root-path `/q`); the business API is on 8106.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | OIDC client secret — **override in prod** |
| `SCA_SERVICE_URL` | `http://localhost:8110` | sca-service base URL (REST client) |
| `OPA_URL` | `http://localhost:8181` | OPA sidecar |
| `OPA_PATH` | `/v1/data/openbank/rest/allow` | OPA decision path |
| `AUTHZ_ENFORCE` | `false` | flip to `true` to enforce OPA decisions (ADR 0034) |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build provenance surfaced in `/api/v1/info` |

DB (reactive): `postgresql://localhost:5432/openbank_consents`; Kafka `localhost:29092`; Redis `redis://localhost:6379`. Rate limiting is on (`openbank.rate-limit.max-concurrent-requests=150`).

## Serverless tier (ADR 0057)

consent-service is on the **request-driven critical path** (validate is called inline before serving Open-Banking data), so it is **not** a scale-to-zero candidate — cold-start latency on a validate call would violate the latency SLO and stall TPP traffic. It runs as an always-on deployment with a warm minimum replica count. (If a tiering table is published in `openbank-infra`, consent-service is classified accordingly there.)

## Health checks

- **Liveness:** `/q/health/live` (port 8085) — JVM + ArC running.
- **Readiness:** `/q/health/ready` (port 8085) — DB pool + Kafka producer + Redis reachable.

SmallRye Health is mounted at `/q/health`. Probes should target the management port 8085.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="openbank-consent-service"}` |
| Latency p95 `validate` | < 50 ms | `http_server_requests_seconds{uri=~".*/validate",quantile=0.95}` |
| Latency p95 `POST /consents` | < 300 ms | includes DB write |
| Latency p95 `activate` | < 500 ms | includes synchronous SCA verification round-trip |
| Outbox lag | < 10 s | dispatcher runs every 5 s, batch 25 |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag growing

1. Count pending: `SELECT count(*) FROM consent_outbox WHERE status='PENDING';`
2. Inspect failures: `SELECT event_id, attempt_count, last_error FROM consent_outbox WHERE last_error IS NOT NULL ORDER BY updated_at DESC LIMIT 20;`
3. Check Kafka reachability and dispatcher logs (`ConsentOutboxDispatcher`).
4. The dispatcher circuit-breaker may be open — confirm broker health, then it self-recovers on the next 5 s tick.

### Activation returns 503

Symptom: `POST /{id}/activate` → `503 SERVICE_UNAVAILABLE`. Cause: sca-service unreachable after retries / open circuit breaker. Action: check `SCA_SERVICE_URL`, sca-service health, and network policy; activation is safe to retry once SCA is back (the consent stays `PENDING_SCA`).

### Activation returns 422 SCA not completed/mismatch

The referenced challenge is not `COMPLETED`, or its `partyId`/`purpose` (`CONSENT_GRANT`) does not match. This is expected when the customer has not finished SCA — not an incident. No auto-approve fallback exists (ADR 0021).

### Flyway checksum mismatch on startup

Cause: an applied migration was edited. Temporary fix: set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the gitops env, let it settle, then remove. Never rewrite an applied migration — add a new `V{n}`.

## Tech-stack version matrix

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| PostgreSQL | 16 |
| Hibernate Reactive (Panache) | via Quarkus BOM |

## Deploy / release

- **Versioning:** per-service SemVer in `version.txt` (currently `0.2.0`), owned by **release-please** — feature/fix PRs do **not** hand-edit it (CLAUDE.md #3).
- **API contract version:** `openapi.yaml info.version` (`1.0.0`) is a separate axis (ADR 0048).
- **Money-path:** every change needs 2 approvals + an up-to-date threat model (`docs/threat-models/openbank-consent-service.md`, ADR 0030) and is never auto-merged.
- **CD:** image built host-side (fast-jar) and rolled out via ArgoCD from the gitops manifests.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Independent review of a pending request

**Scope.** `consent.grant`, `consent.revoke`.

Check the subject, scope and duration of the consent. Verify service-driven grants and revocations separately before rollout.

Use `/api/v1/consents/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `consent.approval.read` and
PATCH with `consent.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.consentDisposition` prepares the vote. Its staff session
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
