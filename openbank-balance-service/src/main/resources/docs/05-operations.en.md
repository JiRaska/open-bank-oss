# Operations

## Build & run

```bash
./gradlew :openbank-balance-service:quarkusBuild
./gradlew :openbank-balance-service:quarkusDev

docker compose -f openbank-infra/docker-compose.yml build balance-service
docker compose -f openbank-infra/docker-compose.yml up -d balance-service
```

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

### Booked vs ledger divergence

A daily recon job (see `04-data.md`) emits a `balance.reconciliation.diverged.v1` event. Actions:

1. Identify affected accounts
2. Replay from the last known consistent checkpoint timestamp
3. If replay does not fix → manual adjustment via the audit trail (requires sign-off from 2 compliance officers)

### Hold expiry worker stalled

Symptom: `balance_holds WHERE expires_at < now() AND released_at IS NULL` has > 0 rows older than 5 min.

1. Check `BalanceOutboxDispatcher` logs
2. Restart the pod
3. If the problem persists: run `POST /q/admin/expire-holds` (internal admin endpoint)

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

## Daily balance reconciliation liveness

The daily reconciliation counts a completed report after persistence. Detected
drift is reported separately. A failure to produce the report records a failed
workflow outcome and leaves liveness unchanged.

## Branch-book reconciliation liveness

The `branch-book-reconciliation` workflow counts completed reconciliation reports. A run with
no banks to reconcile refreshes liveness as `nothing_to_do`. An interrupted run with some reports
completed is `degraded`, and a failure before any report completes is `failed`. Neither refreshes
liveness. Disabled runs and runs that did not acquire the cluster lock emit no outcome.

## Reconciliation freshness watchdog

The watchdog records a completed freshness check after the lock transaction
finishes. Stale or missing reports still raise their operational alerts. Read
or lock failures record a failed outcome and leave workflow liveness unchanged.

## Value-date roll

The scheduler counts maturity announcements after the outbox transaction
commits. A missing balance counts as incomplete and the rest of the batch
continues. An incomplete run leaves workflow liveness unchanged.

## Legal disbursement expiry checks

The scheduler counts settled provisional entries and first observations of
overdue disbursements. It publishes these results after the lock transaction
commits. Overdue disbursements still require the existing review and release
process.
