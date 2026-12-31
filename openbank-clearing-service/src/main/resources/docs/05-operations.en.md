# Operations

## Build & run

```bash
# Build (fast-jar — never uber-jar, per CLAUDE.md GitOps rules)
./gradlew :openbank-clearing-service:quarkusBuild

# Dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-clearing-service:quarkusDev

# Local gate before a PR
./gradlew detekt ktlintCheck koverVerify build
```

Coverage floor: Kover LINE bound `minValue = 40` (excludes `@Path`, `@ApplicationScoped`, `@RegisterForReflection` annotated classes). As a money-path service, the effective floor ratchets higher over time and must never be lowered.

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints & ports

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/clearing/...` | 8124 | business REST API |
| `/api/v1/info` | 8124 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 (mgmt) | **Docs-as-Service** (this documentation) |
| `/api/docs` | 8124 | Swagger UI (`always-include: true`) |
| `/q/openapi` | 8124 | OpenAPI spec |
| `/q/health` | 8085 (mgmt) | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 (mgmt) | Prometheus (Micrometer) |

The **management interface** is enabled (`quarkus.management.enabled: true`) on port **8085**, host `0.0.0.0`, root-path `/q`. Application HTTP is on **8124**.

## Configuration

| Config / env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| `quarkus.datasource.reactive.url` | `postgresql://localhost:5432/openbank_clearing` | DB |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — override in prod |
| `quarkus.oidc.auth-server-url` | `http://localhost:8080/realms/openbank` | OIDC issuer |
| `quarkus.redis.hosts` | `redis://localhost:6379` | Valkey |
| Kafka topic | `openbank.clearing.batch.event` | channel `clearing-events-out` |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | OPA advisory vs enforce |
| `openbank.clearing.batch-size` | `1000` | max items pulled per cycle |
| `openbank.clearing.netting-enabled` | `true` | net settlement |
| `openbank.clearing.settlement-cycle-hours` | `4` | cycle cadence (config; scheduling TBD) |
| `openbank.outbox.batch-size` | `250` | bounded rows atomically claimed per dispatcher tick |
| `openbank.outbox.poll-interval` / `initial-delay` | `2s` / `5s` | outbox dispatcher cadence |
| `openbank.rate-limit.max-concurrent-requests` | `500` | concurrency guard |

The `CHANGE_ME_LOCAL_DEV_ONLY` placeholders must be replaced by Vault-injected secrets in production (ADR-0017).

## Health checks

- **Liveness:** `/q/health/live` (mgmt port 8085) — JVM + ArC running.
- **Readiness:** `/q/health/ready` — DB / Kafka producer readiness.

Security response headers are set globally in `application.yaml` (`X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Content-Security-Policy: default-src 'self'`, HSTS, etc.).

## Serverless / workload tier (ADR-0057)

Clearing is a **money-path** service. Under the ADR-0057 four-tier model the candidate tier depends on traffic shape:

- The settlement work is inherently **periodic** (`settlement-cycle-hours: 4`) and the outbox dispatcher is a resident `@Scheduled` loop, which points toward **T2 (event/consumer)** with a resident pod rather than scale-to-zero.
- A money-path *hot* path may not scale-to-zero where a cold-start gap is unacceptable (**T0 — Always-on**, `minReplicas ≥ 1`).
- The actual tier is **derived from measured traffic** by the FinOps classifier, not hand-assigned here — treat the binding tier as **TBD / classifier-derived**.

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="openbank-clearing-service"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds` |
| Latency p95 submit | < 300 ms | DB write |
| Outbox lag | < 10 s under the healthy-broker design load | pending-age on `clearing_outbox` |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag growing
1. `SELECT count(*) FROM clearing_outbox WHERE status='PENDING';`
2. Check Kafka reachability for topic `openbank.clearing.batch.event`.
3. Inspect dispatcher logs: `kubectl logs -l app=openbank-clearing-service | grep ClearingOutboxDispatcher`.
4. The dispatcher atomically claims at most 250 rows per tick with circuit-breaker/bulkhead;
   persistent FAILED rows carry `last_error`. A maximum 1,000-item settlement therefore requires
   four bounded claims. If broker publish latency makes those claims approach the 30 s dispatcher
   timeout, reduce `openbank.outbox.batch-size`; no event or database migration rollback is needed.

### Items stuck PENDING in an unsettleable currency
`openbank_clearing_unsettleable_pending_items{currency}` > 0 (and a WARN `[clearing-cycle] … left unbatched` per cycle) means items were accepted in a currency with no settlement GL pair; the cycle deliberately leaves them PENDING (#11974). Either seed the Customer Cash Clearing + Scheme Settlement GLs for that currency (ledger migration + `NetSettlementJournalFactory`) — they settle on the next cycle — or return the payments upstream. Never hand-move them into a batch of another currency.

A WARN `[clearing-cycle] … have no recorded rail` means PENDING items written before V12 carry no rail (#12004); no cycle selects them, by design, so they never settle on a guessed rail. Set `clearing_items.rail` for each to the rail it was submitted for (from the originating payment) and the next cycle of that rail clears it. The sandbox held 0 items when V12 shipped.

### Settle/trigger returns 500
Body is `{ "error": "<message>" }`. Common cause: `settleBatch` with an unknown id → `IllegalArgumentException("Batch not found")`. Verify the batch id; reads via `GET /batches/{id}`.

### Flyway checksum mismatch on start
Never edit applied migrations. If a live DB blocks startup, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` temporarily (per CLAUDE.md), then remove once settled. Note `validate-on-migrate` is already `false` here.

### DB connection issues at boot
`flyway.connect-retries: 10`, `connect-retries-interval: 2S` — the service retries DB connection on startup; check Postgres availability if it loops.

## Deploy / release

- Per-service path-scoped CI builds only the changed service. Image build is **fast-jar**, host-side Gradle (`openbank-infra/scripts/build-push-service.sh openbank-clearing-service`).
- **Release axis:** release-please owns `version.txt` (currently `0.2.0`); do not hand-bump.
- **GitOps image-tag conflicts:** take `--ours` for image lines (CLAUDE.md), never blind `--theirs`.
- **Money-path gate:** PRs need 2 approvals + an up-to-date threat model (`docs/threat-models/openbank-clearing-service.md`).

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

**Scope.** `clearingBatch.settle`.

Check the complete batch reference and settlement scope. Verify the resulting batch status in the clearing register after the maker retries.

Use `/api/v1/clearing/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_PAYMENTS`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `clearingBatch.approval.read` and
PATCH with `clearingBatch.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.clearingDisposition` prepares the vote. Its staff session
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
