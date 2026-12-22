# Operations

## Build

```
./gradlew :openbank-tpp-registry-service:build      # compile + test the service
./gradlew detekt ktlintCheck koverVerify build      # the local gate before a PR
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

The service uses the `openbank.quarkus-service` convention plugin and `openbank-libs`. CI is path-scoped — only changed services build (ADR-0029).

### Image build

Always **fast-jar**, host-side build (never in-Docker Gradle):

```
openbank-infra/scripts/build-push-service.sh openbank-tpp-registry-service
```

`build-push-service.sh` runs `quarkusBuild` locally first, then Dockerfile.deploy COPYs `quarkus-app/` onto the golden runtime. Never use uber-jar — it leaves `quarkus-app/` empty and crashloops.

## Configuration (key env vars)

| Variable | Purpose | Default |
|---|---|---|
| `POSTGRES_PASSWORD` | DB credential | `CHANGE_ME_LOCAL_DEV_ONLY` (blocked in prod) |
| `OIDC_CLIENT_SECRET` | Keycloak client secret | `CHANGE_ME_LOCAL_DEV_ONLY` |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | OPA sidecar PDP | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` |
| `AUTHZ_ENFORCE` | flip OPA from advisory to enforce | `false` |
| `BUILD_TIME` / `GIT_COMMIT` | BuildInfo for `/api/v1/info` | `unknown` |

- **App port:** 8108. **Management port:** 8085 (`/q` root: health, docs, metrics).
- **Datasource:** `openbank_tpp_registry` on PostgreSQL; reactive + JDBC (Flyway) URLs.
- **Kafka:** bootstrap from `quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers`; outgoing channel `tpp-events-out` → topic `openbank.tpp.registry.event`.
- **Redis:** `redis://localhost:6379` (idempotency).
- **Rate limiting:** `openbank.rate-limit.enabled=true`, `max-concurrent-requests=50`.
- **Security headers** (CSP, HSTS, X-Frame-Options DENY, nosniff, Referrer-Policy, Permissions-Policy) set via `quarkus.http.header.*`.

## Serverless tier (ADR-0057)

Per the scale-to-zero workload tiers and FinOps classifier (ADR-0057), tpp-registry is a **low-traffic control-plane registry** read mostly by `psd2-service` on the AIS/PIS hot path. The authorization check is latency-sensitive, so the realistic tier is **warm/min-replicas ≥ 1** (do not scale to zero on the read path that PSD2 depends on). Confirm the tier assignment in the FinOps classifier output for this service — exact tier label is **TBD** until classified there.

## Health & probes

- **Liveness/Readiness:** SmallRye Health at `/q/health` (root-path `/q/health`), served on the management port 8085. Readiness covers the reactive datasource and Kafka client.
- **Startup:** Flyway `migrate-at-start` with `connect-retries: 10` / `2S` interval — tolerates DB not-yet-ready on cold start.

## Observability

- **Tracing/metrics:** OpenTelemetry OTLP exporter → `http://localhost:4317` (configurable); `service.name = openbank-tpp-registry-service`.
- **Logs:** JSON console logging (structured) in non-dev profiles.

## SLO (proposed)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Indicator | Target |
|---|---|
| `GET /check` availability | 99.9% (PSD2 hot path dependency) |
| `GET /check` p99 latency | ≤ 50 ms (in-cluster) |
| Register/blacklist availability | 99.5% |
| RTO / RPO | RTO 15 min / RPO 5 min (stateless app; state in PostgreSQL) |

## Runbooks

### TPP authorization check failing for a known-good TPP
1. `GET /api/v1/tpp-registry/{tppId}` — confirm `status=ACTIVE` and the role is present.
2. Check `qwac_expires_at` — an expired QWAC yields `403` with reason "QWAC certificate expired".
3. If status is `BLACKLISTED`, inspect `blacklist_reason` / `blacklisted_at`.

### Emergency blacklist (compromised / de-licensed TPP)
1. `POST /api/v1/tpp-registry/{tppId}/blacklist` with `{ "reason": "<incident ref>" }` and an `Idempotency-Key`.
2. Verify `GET /check` now returns `403`. PSD2 surfaces will reject the TPP on next call.

### Outbox not draining
1. Query `tpp_outbox WHERE status='PENDING' ORDER BY created_at` for backlog.
2. Inspect `last_error` / `attempt_count` on `FAILED` rows; check Kafka connectivity (`tpp-events-out`).
3. The dispatcher runs every 5 s (`@Scheduled`, batch 25); a wedged scheduler is restored by a pod restart.

### Flyway checksum mismatch on startup
- Never rewrite an applied migration. If a checksum mismatch crashes startup, set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the gitops env, let it settle, then remove.

## Release

Released component (has `version.txt`, currently `0.3.0`). Versioning/changelog are owned by release-please from Conventional Commits — do not hand-edit `version.txt` or `CHANGELOG.md`. The `openapi.yaml:info.version` is a separate API-contract axis (ADR-0048).

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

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
