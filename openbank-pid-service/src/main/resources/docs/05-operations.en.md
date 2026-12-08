# Operations

## Build & run

```bash
# Build (locally, fast-jar — never uber-jar)
./gradlew :openbank-pid-service:quarkusBuild

# Run dev mode (live reload)
./gradlew :openbank-pid-service:quarkusDev

# Container (fast-jar, runs as non-root user `openbank`)
openbank-infra/scripts/build-push-service.sh pid-service
```

The image is assembled by `.github/workflows/Dockerfile.deploy` from a host-side fast-jar: it copies the `quarkus-app/` layout into the `eclipse-temurin:25-jre` runtime base (glibc, #3354) and starts with `-XX:+UseZGC`. `openbank-pid-service/Dockerfile` builds nothing (#3016) — the pipeline reads exactly one thing from it, the `EXPOSE` line.

## Endpoints / ports

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/parties/...` | 8105 | business REST API |
| `/api/v1/info` | 8105 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

> Quarkus **management interface is enabled on port 8085** (`quarkus.management.enabled=true`, root-path `/q`). Health, metrics, OpenAPI and the docs resource are served there; the business API stays on 8105. The Dockerfile `EXPOSE`s 8105 — ensure 8085 is also exposed/scraped in the k8s manifest.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `QUARKUS_DATASOURCE_REACTIVE_URL` | `postgresql://localhost:5432/openbank_pid` | reactive DB URL |
| `QUARKUS_DATASOURCE_JDBC_URL` | `jdbc:postgresql://localhost:5432/openbank_pid` | JDBC URL (Flyway) |
| `QUARKUS_DATASOURCE_USERNAME` / `_PASSWORD` | `openbank` / `CHANGE_ME_LOCAL_DEV_ONLY` | DB creds — **override in prod via Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://localhost:8080/realms/openbank` | Keycloak issuer |
| `QUARKUS_OIDC_CLIENT_ID` / `_CREDENTIALS_SECRET` | `openbank-services` / `CHANGE_ME...` | OIDC client |
| `QUARKUS_OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OpenTelemetry traces |
| `OPA_URL` / `OPA_PATH` / `OPA_TIMEOUT_MS` | `http://localhost:8181` / `/v1/data/openbank/rest/allow` / `500` | OPA sidecar (ADR-0034) |
| `AUTHZ_ENFORCE` | `false` | `@Authorize` enforce vs advisory |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata for `/api/v1/info` |
| `QUARKUS_LOG_LEVEL` | `INFO` | log level |
| `openbank.pid.eudi.trusted-list.allowed-hosts` | unset (empty allowlist) | HTTPS hosts permitted for the signed trusted-list URL pull |

Security headers (CSP, HSTS, X-Frame-Options DENY, nosniff, Referrer-Policy, Permissions-Policy) are set globally in `application.yaml`.

When `openbank.pid.eudi.trusted-list.url` is configured, list its external hostname in `openbank.pid.eudi.trusted-list.allowed-hosts`; setting the URL alone does not enable fetching. The pull uses `SafeHttpClient`, which checks public DNS addresses, pins the connection, verifies TLS for the original hostname, refuses redirects and caps the response body. A failed fetch or signature check leaves the current trust store unchanged. The inline signed-list source does not use network egress.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC. Pod restart on failure.
- **Readiness:** `/q/health/ready` — reactive DB pool + Kafka producer (SmallRye Health).

Probe example (port 8085 management):

```yaml
livenessProbe:
  httpGet: { path: /q/health/live, port: 8085 }
  initialDelaySeconds: 30
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /q/health/ready, port: 8085 }
  initialDelaySeconds: 10
  periodSeconds: 5
```

## Workload tier (ADR-0057)

pid-service is **not money-path** and identity reads/writes are bursty rather than constant. It is a candidate for a **scale-to-zero / scale-from-zero tier** under the FinOps workload classifier (ADR-0057). Tier classification is TBD — confirm against the deployed manifest.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="pid-service"}` |
| Latency p95 GET `/parties/{id}` | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST `/parties` | < 300 ms | includes DB write + event publish |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Duplicate-identity / 409 on create
Symptom: `409 CONFLICT` "Party with bankID sub … already exists" or external-id unique violation. Cause: the bankID `sub` (or another `(id_type,id_value)`) is already mapped. Action: resolve the existing party via `GET /by-external-id?type=BANKID_SUB&value=…` and reuse it — do not force a second party (one-person = one-party invariant).

### Invalid PID case transition (400)
Symptom: `400 VALIDATION_ERROR` from `/parties/{id}/case`. Cause: the requested `status` is not a legal next state from the current case status. Action: read current `caseLifecycle.status` and pick a permitted transition (the `CaseTransitionEngine` rules define the graph).

### DB connection issues
Reactive PG pool exhausted → readiness fails. Check `pg_stat_activity` for `application_name` of the service; kill long-running queries; raise pool size via config map.

## Tech-stack version matrix

Versions are pinned centrally in `libs.versions.toml` (Quarkus BOM) and surfaced in `/api/v1/info`.

| Component | Version |
|---|---|
| Kotlin | per root toolchain (Kotlin 2.x) |
| Quarkus | per `libs.quarkus.bom` (3.x LTS) |
| JDK runtime | 25 (Eclipse Temurin) |
| PostgreSQL driver | Quarkus reactive PG + JDBC |
| Kafka client | SmallRye Reactive Messaging |

(Exact pinned versions are read from `gradle/libs.versions.toml` at build time — see `/api/v1/info`.)

## Deploy / release

- **Versioning:** `version.txt` (currently `0.3.0`) owned by release-please; conventional commits drive the bump. The release axis is independent from `openapi.yaml:info.version` (ADR-0048).
- **CI:** path-scoped per-service pipeline (build only on changes under `openbank-pid-service/src/main/**`); `detekt`, `ktlintCheck`, `koverVerify`, tests, SBOM, image build.
- **CD:** ArgoCD picks up the new image tag from the GitOps manifest.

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
