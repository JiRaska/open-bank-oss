# Operations

## Build & run

```bash
# Build (fast-jar — never uber-jar)
./gradlew :openbank-card-issuance-service:quarkusBuild

# Run dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-card-issuance-service:quarkusDev

# Generic infra build/push
openbank-infra/scripts/build-push-service.sh card-issuance-service
```

The service uses the shared `openbank.quarkus-service` Gradle convention; the host-side build produces a **fast-jar** (`quarkus-app/`), and `Dockerfile.deploy` copies that layout onto the golden runtime.

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints & ports

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/cards/...` | 8118 | business REST API |
| `/api/docs` | 8118 | Swagger UI |
| `/api/v1/info` | 8118 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

The **management interface is enabled on a separate port 8085** (`quarkus.management.enabled`, `root-path: /q`); the app listens on **8118**.

## Configuration

| Config | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod via Vault** |
| reactive datasource URL | `postgresql://localhost:5432/openbank_cards` | PostgreSQL |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **override in prod** |
| OIDC auth-server | `http://localhost:8080/realms/openbank` | issuer |
| Kafka bootstrap | `localhost:29092` | brokers |
| Redis hosts | `redis://localhost:6379` | Valkey/Redis |
| OTel OTLP endpoint | `http://localhost:4317` | tracing |
| `openbank.rate-limit.max-concurrent-requests` | `200` | concurrency cap |
| `openbank.card.pan-vault-backfill.enabled` | `true` | mint a synthetic PAN at boot for non-terminal cards issued before the vault (`pan_encrypted IS NULL`), preserving each card's displayed last 4. Idempotent, non-blocking, and never fails the boot; it logs one `[pan-vault-backfill]` summary line per start |
| `openbank.card.envelope.bao-addr` | `https://openbao.vault.svc:8203` | OpenBao Transit for the ADR-0262 DEK unwrap; TLS only since #18710 |
| `openbank.card.envelope.bao-ca-file` | unset | PEM CA trusted for the OpenBao leg (and nothing else); the deployment mounts the openbank-ca `ca.crt` |

Security headers (`X-Content-Type-Options`, `X-Frame-Options: DENY`, CSP `default-src 'self'`, HSTS, etc.) are set globally in `application.yaml`. Logs are JSON in non-dev profiles.

## Health checks

- **Liveness:** `/q/health/live`
- **Readiness:** `/q/health/ready` — backed by SmallRye Health (DB / Kafka producer reachability)

Probes target the management port **8085**.

## Serverless / workload tier (ADR-0057)

Per [ADR-0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md) (scale-to-zero workload tiers + FinOps classifier), card-issuance is a low-traffic, request-driven service and is a candidate for a scale-to-zero / scale-from-zero tier. **Constraint:** the outbox dispatcher runs on a `@Scheduled` tick (every 5s) and the Deployment is pinned to `replicas: 1` for single-writer ordering (ADR-0050 N4) — so any scale-to-zero policy must keep exactly one replica when there is undelivered outbox work. The authoritative tier classification is derived by the FinOps classifier, not declared here.

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | `up{service="card-issuance-service"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds` |
| Latency p95 POST (issue) | < 300 ms | includes DB write + outbox insert |
| Outbox lag | < 10 s | dispatcher runs every 5s; pending-row age |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag growing

1. Count undelivered rows: `SELECT count(*) FROM card_outbox WHERE status='PENDING'`.
2. Check Kafka reachability from the pod (the publisher is circuit-broken: repeated failures open the breaker for ~5s).
3. Tail dispatcher logs: `kubectl logs -l app=card-issuance-service | grep CardOutboxDispatcher`.
4. Inspect `FAILED`/`DEAD` rows: `SELECT event_id, attempt_count, last_error FROM card_outbox WHERE status IN ('FAILED','DEAD')`.

### Flyway checksum mismatch on startup

Never edit an applied migration. If a checksum mismatch blocks startup, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the gitops env, let it settle, then remove it. (`validate-on-migrate` is already `false` here.)

### Issue returns an existing card unexpectedly

This is by design: the `Idempotency-Key` matched an existing `cards.idempotency_key`. Use a fresh key for a genuinely new card.

### Kafka consumer group or offset reset looks ignored
- The consumer `group.id` and `auto.offset.reset` are not taken from dotted YAML keys (SmallRye quotes them, so the connector never sees them). In the cluster they come from the `card-issuance-service-msg-override` ConfigMap (a properties file loaded with `config_ordinal=500`). If a consumer polls with the wrong group or offset, check that ConfigMap first, not `application.yaml`.

- Dead letters for `delegation-events-in` go to the explicit topic `openbank.dlq.card-issuance.delegation-events-in` (nested `dead-letter-queue: topic:` in `application.yaml`, KafkaTopic CR in `kafka-dlq-topics.yaml`, Write ACL on the service KafkaUser). The implicit `dead-letter-topic-delegation-events-in` was shared with account-service and is no longer used.

## Testing & CI

- Unit: `CardTest` (state machine), `CardServiceTest`, `CardOutboxDispatchTest`.
- Integration: `CardOutboxDispatchIT` with `PostgresRedisTestResource` — isolated PostgreSQL + Valkey per test JVM via Testcontainers (CI infra sweep #578); Kafka is in-memory. The scheduler is disabled under `%test` so the IT drives `dispatchScheduledBatch()` explicitly.
- Governance: the CI gate `hibernate-sequence-guard` guards the `<table>_seq` convention.
- Coverage is ratchet-only (kover); card-issuance is **not** money-path so the higher money-path floor does not apply.

## Deploy / release

- Versioning: per-service `version.txt` (currently `0.3.0`), owned by release-please from Conventional Commits. Do not hand-edit.
- CD: ArgoCD picks up the new image tag from the gitops manifests.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
