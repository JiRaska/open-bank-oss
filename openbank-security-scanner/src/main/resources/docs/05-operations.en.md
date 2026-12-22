# Operations

## Build & run

```bash
# Build (locally)
./gradlew :openbank-security-scanner:quarkusBuild

# Run dev mode (live reload)
./gradlew :openbank-security-scanner:quarkusDev

# Docker (from openbank-infra/)
docker compose build security-scanner
docker compose up -d security-scanner
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/security/...` | 8120 | Security scan REST API |
| `/api/v1/ict-incidents/...` | 8120 | ICT incident management API |
| `/api/v1/info` | 8120 | ServiceInfoResource (build metadata) |
| `/q/openbank/docs` | 8120 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8120 | OpenAPI spec |
| `/q/swagger-ui` | 8120 | Swagger UI (dev only) |
| `/q/health` | 8120 | liveness + readiness |
| `/q/metrics` | 8120 | Prometheus |

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_HOST` | `localhost` | DB host (in docker: `openbank-postgres`) |
| `POSTGRES_PASSWORD` | `openbank_pgpass_local_dev` | DB password — **MUST be overridden in prod via Vault** |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:29092` | Kafka brokers |
| `QUARKUS_LOG_LEVEL` | `INFO` | per-package: `com.openbank.securityscanner=DEBUG` |

### Scanner service list (application.yaml)

```yaml
openbank:
  security-scanner:
    scan-interval-minutes: 30
    services:
      - name: account-service
        url: http://account-service:8100
        port: 8100
      - name: sanctions-service
        url: http://sanctions-service:8123
        port: 8123
      # ... 25 more services
```

To add a new service to the scan list, add an entry to `openbank.security-scanner.services` in the service config and deploy.

## Health checks

- **Liveness:** `/q/health/live` — JVM + ArC running. Pod restart on failure.
- **Readiness:** `/q/health/ready` — DB connection pool + Kafka producer.

Note: Redis is NOT a dependency of this service (no idempotency store used). The DB connection is
checked but holds no business data — see [04 — Data](./04-data.md).

```yaml
livenessProbe:
  httpGet: { path: /q/health/live, port: 8120 }
  initialDelaySeconds: 30
  periodSeconds: 10
readinessProbe:
  httpGet: { path: /q/health/ready, port: 8120 }
  initialDelaySeconds: 10
  periodSeconds: 5
```

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.5% (lower than money-path — not customer-facing) | `up{service="security-scanner"}` |
| Scheduled scan completion | < 90 s for 27 services | `security_scan_duration_seconds` |
| Latency p95 GET /report | < 50 ms | in-memory cache |
| ICT incident API p95 | < 200 ms | atomic incident + outbox write |

## Runbooks

### Scheduled scan not running

1. Check scheduler logs: `kubectl logs -l app=security-scanner | grep scheduledScan`
2. Verify service is running: `kubectl get pod -l app=security-scanner`
3. Trigger manually: `POST /api/v1/security/scan`
4. Check config: `openbank.security-scanner.scan-interval-minutes` must be > 0.

### Service showing as unreachable in report

Symptom: `reachable: false`, grade `F` for a service.

1. Verify the service is running: `kubectl get pod -l app={service-name}`
2. Verify the URL in `openbank.security-scanner.services` config is correct.
3. Check network policy — scanner must have egress to all service ports.
4. The management port (8085) probe falls back to API URL — if neither responds, the service is truly down.

### All services showing grade F (CRITICAL)

Likely a network policy or DNS issue.

1. Check pod logs for Java exceptions: `kubectl logs -l app=security-scanner | grep "java.net"`
2. Verify DNS from scanner pod: `kubectl exec -it <scanner-pod> -- nslookup account-service`
3. Verify egress policy allows scanner to reach cluster services.

### ICT incident event missing downstream

Incident transitions remain in `ict_incident_outbox` until the relay marks them sent. The relay is
enabled in the deployed configuration (`OPENBANK_OUTBOX_DISPATCH_ENABLED=true`, #4942); setting it
back to `false` pauses delivery without losing incidents, which stay durable in the outbox.

1. Check relay errors and `openbank_outbox_backlog{service="security-scanner"}`.
2. Check the broker: `kcat -L -b kafka:9092`
3. Confirm the topic received it: read the tail of `openbank.security.ict.incident`.
4. Inspect `ict_incident_outbox` status and retry the relay; do not create a duplicate incident.

### Scan results empty after a restart

Expected, not a fault: scan state is in-memory only. A restarted pod serves an empty report until
the first scheduled scan completes (2 minutes after startup, then every 30 minutes). Trigger
`POST /api/v1/security/scan` to fill it immediately. In-flight ICT incidents do NOT come back.

### P1_CRITICAL ICT incident — regulatory reporting

Timeline (DORA Art. 17):
1. **T+0** — incident detected, `POST /api/v1/ict-incidents` with `severity=P1_CRITICAL`
2. **T+4h** — initial report to CNB; `POST /api/v1/ict-incidents/{id}/regulatory-report` with `regulatoryReportId`
3. **T+24h** — intermediate report to CNB (if not yet resolved)
4. **T+resolved** — final report to CNB; `PATCH /status` with `status=RESOLVED` + rto/rpo

## Tech-stack version matrix

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| Quarkus | 3.33.2 LTS |
| JDK runtime | 25 (Temurin jlink on openbank-golden-runtime) |
| Gradle | 9.5.1 |
| PostgreSQL driver | 42.7.x |
| Kafka client | 3.7.x |

## Deploy / release

Per-service CI pipeline (`.github/workflows/ci-security-scanner.yml`):

1. `./gradlew :openbank-security-scanner:test` — unit + integration tests
2. `./gradlew :openbank-security-scanner:quarkusBuild` — fast-jar build
3. CycloneDX SBOM generation
4. Docker image build → push to registry
5. CD: ArgoCD picks up the new tag from the GitOps manifest

## Local dev notes

The scanner probes services by URL — in dev mode, the service list should be overridden in `application.yaml` to point to locally running services. Alternatively, run with `QUARKUS_PROFILE=test` where the service list is empty and scans produce empty reports.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
