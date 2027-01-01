# Operations

## Build & run

```bash
./gradlew :openbank-balance-service:quarkusBuild
./gradlew :openbank-balance-service:quarkusDev

docker compose -f openbank-infra/docker-compose.yml build balance-service
docker compose -f openbank-infra/docker-compose.yml up -d balance-service
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/balances/...` | 8103 | business REST |
| `/api/v1/info` | 8103 | ServiceInfo |
| `/q/openbank/docs` | 8103 | **Docs-as-Service** (this documentation) |
| `/q/openapi`, `/q/swagger-ui` | 8103 | API contract + browser UI |
| `/q/health/{live,ready}` | 8085 | probes (separate mgmt port) |
| `/q/metrics` | 8085 | Prometheus |

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `QUARKUS_DATASOURCE_REACTIVE_URL` | `postgresql://localhost:5432/openbank_balance` | DB |
| `QUARKUS_DATASOURCE_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — prod via Vault (ADR 0017) |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka |
| `QUARKUS_REDIS_HOSTS` | `redis://localhost:6379` | idempotency |
| `OPENBANK_BALANCE_LOW_THRESHOLD_EUR` | `100.00` | triggers `balance.low.v1` |
| `OPENBANK_HOLDS_EXPIRY_INTERVAL` | `5m` | expired-holds scan |
| `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM` | unset (any algorithm the realm JWKS supports) | Pins the Keycloak token signature algorithm for the default tenant and the `mcp-customer` tenant. GitOps sets `ES256` once the realms sign with it, so an RS256 token is refused even while the realm still publishes its RSA key (#17700). |

⬜ **This does not happen.** No `BootstrapVerifier` exists (`git grep BootstrapVerifier -- '*.kt'` returns 0; ADR-0017 prescribes one and its own delivery note records it was never shipped), so the `CHANGE_ME_LOCAL_DEV_ONLY` above does not abort startup in prod. In the deployment, `balance-service.yaml` takes credentials through `secretKeyRef` from ESO/OpenBao (ADR-0007) and carries no placeholder — the property is held by configuration, not by a boot-time control (#8426).

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target |
|---|---|
| Availability | 99.95% |
| `GET /balances/{id}` p95 | < 50 ms |
| `POST /holds` p95 | < 100 ms |
| Kafka consumer lag | < 1 s p99 |
| Outbox lag | < 2 s p99 |

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC
- **Readiness:** `/q/health/ready` — DB pool + Kafka consumer + producer + Redis

## Runbooks

### `optimistic-lock-conflict` rate rising

1. Check Prometheus: `rate(http_server_requests_seconds_count{status="409", code="optimistic-lock-conflict"}[5m])`
2. If > 5 req/s → card authorisations are hammering the same account. Possible scenarios:
   - two card terminals at once → expected, client retries
   - bot fraud testing → contact fraud-detection
3. Mitigation: widen retry with exponential backoff in the transaction-service consumer

### Concurrent hold placement

New holds for the same account and currency wait for the same PostgreSQL balance
row lock. Once the lock is acquired, Balance rechecks the hold's reference and
evaluates cover against the current value-date balance. A repeated request with
the same account, currency and reference returns the original hold ID without
reserving funds again. A new reservation and its `HOLD_PLACED` outbox event commit
together. Requests with distinct references still require sufficient cover.

If latency rises on hold placement, compare PostgreSQL lock waits with hold
latency for that interval. When a client times out before receiving a hold ID,
reuse the original reference to recover the outcome. A rollback to the previous
Balance image requires no schema migration. Existing holds and outbox records
remain in place.

### Booked vs ledger divergence

A daily recon job (see `04-data.md`) emits a `balance.reconciliation.diverged.v1` event. Actions:

1. Identify affected accounts
2. Replay from the last known consistent checkpoint timestamp
3. If replay does not fix → manual adjustment via the audit trail (requires sign-off from 2 compliance officers)

### Hold expiry worker stalled

Symptom: ordinary non-synthetic holds (`reason` not `LEGAL_PROTECTED_WITHDRAWAL` or `LEGAL_REMITTANCE`) with `expires_at < now()` and `released_at IS NULL` remain more than 5 minutes after expiry. Legal holds and synthetic holds are meant to stay: legal holds until booking or the legal maker-checker release, synthetic holds until their own release path.

1. Check the `balance-ordinary-hold-expiry` workflow liveness gauge and the scheduler logs
2. Restart the pod
3. There is no admin expire-holds endpoint. The job is `OrdinaryHoldExpiryScheduler`.

### A scheduled job failed

Jobs under the cluster lock roll back a failed run and record workflow liveness only after the commit. What the next run recovers depends on the job:

| Job | After a failed run |
|---|---|
| Ordinary hold expiry, legal disbursement expiry | The next run (every 5 minutes by default) selects the same work again. |
| Balance reconciliation | The next daily run checks its own day only. Run a missed day with `POST /api/v1/balances/reconciliation?asOf=YYYY-MM-DD`. |
| Branch-book reconciliation | Reports are written outside the lock's transaction, so those already written stay. The next run writes new ones. |
| Value-date roll | A failed day is not retried (#20412). Only its `BALANCE_UPDATED` announcements are missing; effective balances are derived on read and stay correct. One missed day does not raise `WorkflowLivenessStale`. |

## Tech-stack matrix

Auto-sourced from `BuildInfo`:

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK | 25 LTS |
| PostgreSQL JDBC | 42.7.x |
| Kafka client | 3.7.x |

## Deploy

CI: `.github/workflows/ci-balance-service.yml` — test → quarkusBuild → SBOM → image push → ArgoCD sync.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## MCP customer tenant has no client-id

The named OIDC tenant `mcp-customer` (customer JWTs for `/api/v1/mcp-balances/*`, active only when `BALANCE_MCP_ENABLED` is true) names no `client-id`. A client-id makes Quarkus introspect any token it cannot verify against the JWKS as that client, and without a `credentials.secret` Keycloak answers `401 invalid_client`. Tokens are verified locally against the JWKS and the pinned issuer, and `token.audience: openbank-balance-service` still binds a token to this service. Guard: CI gate `oidc-inbound-introspection-secret`.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

### Synthetic payment reservations

In the sandbox pilot, Balance accepts synthetic CZK reservations only from the verified Transaction
service for the designated source of each leg. Configure `OPENBANK_BALANCE_SYNTHETIC_HOLDS_SOURCE_ACCOUNT_ID`
for outbound. For a round trip, set `OPENBANK_BALANCE_SYNTHETIC_HOLDS_RETURN_ACCOUNT_ID` to that fixture's
distinct return source. Leave it unset for outbound only. Match both accounts to the Edge and Ledger
fixture. Before binding them, finish existing payments and drain active holds on both. Enable
`OPENBANK_BALANCE_SYNTHETIC_HOLDS_ENABLED` only with the approved fixture. To roll back, first
disable new placements, keep the same account binding until existing reservations drain, then remove
the binding or roll back the image. Keep the additive hold origin column for replay and audit.

## Independent review of a pending request

**Scope.** `balance.credit`, `balance.debit`.

Cross-check the direction, amount, currency and affected balance. Verify the settlement and balance-move machine callers separately before rollout.

Use `/api/v1/balances/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `balance.approval.read` and
PATCH with `balance.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.balanceDisposition` prepares the vote. Its staff session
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
