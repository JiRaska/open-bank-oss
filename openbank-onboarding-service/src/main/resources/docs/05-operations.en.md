# Operations

## Build & run

```bash
# Build (locally, fast-jar)
./gradlew :openbank-onboarding-service:quarkusBuild

# Run dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-onboarding-service:quarkusDev

# Docker image (multi-stage; fast-jar, JDK 25 Temurin, ZGC)
openbank-infra/scripts/build-push-service.sh onboarding-service
```

The image is built by `.github/workflows/Dockerfile.deploy` from a host-side fast-jar and runs on `eclipse-temurin:25-jre` (glibc, #3354) as a non-root `openbank` user, entrypoint `java -XX:+UseZGC … -jar /app/quarkus-run.jar`, port 8130. `openbank-onboarding-service/Dockerfile` builds nothing (#3016) — `docker build` against it fails, the context has no `quarkus-app/`; the pipeline reads only its `EXPOSE`.

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/onboarding/records` | 8130 | list / detail read API |
| `/api/v1/onboarding/funnel` | 8130 | KPI tile counts |
| `/api/v1/info` | 8130 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8130 | Swagger UI |
| `/q/openapi` | 8130 | OpenAPI spec |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/health` | 8085 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

A separate **management interface** is enabled (`quarkus.management.enabled=true`, port `8085`, root-path `/q`), so health, metrics and the docs endpoint are served off the management port, away from the business API on 8130.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod** (Vault, ADR-0017) |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — **MUST be overridden in prod** |
| (datasource URL) | `postgresql://localhost:5432/openbank_onboarding` | reactive + JDBC (Flyway) datasource |
| (kafka bootstrap) | `localhost:29092` | `quarkus.smallrye-reactive-messaging.kafka.bootstrap-servers` |
| (oidc auth server) | `http://localhost:8080/realms/openbank` | OIDC issuer |
| (otel endpoint) | `http://localhost:4317` | OpenTelemetry OTLP exporter |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build identification surfaced in `/api/v1/info` |

The placeholder secrets (`CHANGE_ME_LOCAL_DEV_ONLY`) are dev-only and must be supplied from the platform secret store in any non-dev environment.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running.
- **Readiness:** `/q/health/ready` — reactive PostgreSQL connection + Kafka.

Logs are JSON to console (`quarkus.log.console.json=true`) outside `%dev`; tracing via OpenTelemetry OTLP, metrics via Micrometer/Prometheus.

## Serverless / workload tier (ADR-0057)

This service is a **read-model with bursty, operator-driven traffic** (the cockpit is used during business hours) and is event-fed but tolerant of cold starts (consumers resume from `earliest`). It is a good candidate for a **scale-to-zero / scale-from-zero tier** under the ADR-0057 FinOps classifier — exact tier assignment is **TBD** (driven by the classifier, not hand-set here). Trade-off: a cold start adds latency to the first cockpit query and a brief consumer-lag catch-up.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability (business hours) | 99.9% | Prometheus `up{service="openbank-onboarding-service"}` |
| Latency p95 GET | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Projection lag (event → row visible) | < 5 s | Kafka consumer lag on the 3 groups |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Consumer lag / cockpit shows stale data

1. Check consumer-group lag for `onboarding-service-party`, `onboarding-service-kyc`, `onboarding-service-sca`.
2. Check pod logs for `OnboardingEventConsumer` poison-pill errors (`grep "Failed to parse"` / `"Projection failed"`). These are acked, not retried — a spike means a producer schema change.
3. If lag persists, confirm Kafka broker reachability and the topic names match (`openbank.party.events`, `openbank.kyc.events`, `openbank.sca.events`).

### Read-model looks wrong / needs rebuild

Because the table is a pure projection: stop the service, truncate `onboarding_records`, reset the three consumer-group offsets to `earliest`, and restart. The projection re-seeds from the source event log. No coordination with party/kyc/sca writes is needed (read-only).

### Records never persist (fresh DB)

Symptom: events consumed but `onboarding_records` stays empty with `relation "onboarding_records_seq" does not exist` in logs. Cause: Flyway V2 not applied. Fix: ensure both V1 and V2 ran (`migrate-at-start: true`); V2 creates the Hibernate id sequence. See [04 — Data](./04-data.md).

### DB / startup connection retries

Flyway is configured with `connect-retries: 10` at 2s intervals, so a slow-starting PostgreSQL is tolerated at boot.

## Tech-stack version matrix

Surfaced in the `/api/v1/info` payload:

| Component | Version |
|---|---|
| Kotlin | 2.x (project toolchain) |
| Quarkus | 3.x (`enforcedPlatform(libs.quarkus.bom)`) |
| JDK runtime | 25 (Eclipse Temurin, ZGC) |
| PostgreSQL | 16 |
| Persistence | Hibernate Reactive + Panache (reactive PG client) |
| Messaging | SmallRye Reactive Messaging (Kafka) |

## Deploy / release

- **Released component:** has `version.txt` (currently `0.2.0`); release-please owns the release axis. Do not hand-edit `version.txt` or the changelog.
- **API contract axis:** `openapi.yaml:info.version` (`1.0.0`), independent of the release version (ADR-0048).
- **CI:** path-scoped per-service pipeline; fast-jar build, image build/push, ArgoCD picks up the tag.
- **Review rigour:** although onboarding-service holds no money and no system-of-record state, ADR-0068 places it under **money-path review rigour** (2 approvals + threat model) because it is KYC-decision-adjacent.

## Shared configuration defaults

This service's `application.yaml` does not declare the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Advisory authorization (ADR-0034 Phase 5)

Every endpoint carries `@Authorize`, and the deployed pod runs an OPA sidecar reached through `opa.url`, `opa.path` and `opa.timeout-ms` (default 500 ms). Enforcement stays advisory: `authz.enforce` defaults to `false`, so `@RolesAllowed` still decides the response and a would-deny decision is only logged. `openbank.authz.opa-pdp-producer.enabled` is a build-time switch that supplies the policy decision point client; it is off in the test profile, where policy is covered by the rego tests instead. Flipping enforcement is a separate, later change.

Onboarding inspection actions require a verified human staff principal in the advisory policy. Each action
is scoped to an individual endpoint and carries no tenant target. This keeps the shared read and tenant
grants from allowing service accounts that carry staff roles.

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
