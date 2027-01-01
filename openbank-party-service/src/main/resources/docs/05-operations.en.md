# Operations

## Build & run

```bash
# Build (fast-jar — never uber-jar)
./gradlew :openbank-party-service:quarkusBuild

# Dev mode (live reload; OIDC disabled in %dev)
./gradlew :openbank-party-service:quarkusDev

# Local gate before a PR
./gradlew :openbank-party-service:detekt :openbank-party-service:ktlintCheck \
          :openbank-party-service:koverVerify :openbank-party-service:build
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

Integration tests (`PartyApiIT`) run against a per-JVM PostgreSQL + Redpanda (Kafka API) via Testcontainers (CI infra pilot) rather than the shared compose stack — see `build.gradle.kts`. They inherit the runner's `DOCKER_HOST`, falling back to the unix socket.

## Ports & endpoints

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/parties/...` | 8111 | business REST API |
| `/api/v1/info` | 8111 | ServiceInfoResource (build metadata) |
| `/api/docs` | 8111 | Swagger UI |
| `/q/openbank/docs` | 8085 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8085 | OpenAPI spec |
| `/q/health` | 8085 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8085 | Prometheus (Micrometer) |

Management interface is enabled on port **8085** (`quarkus.management`, root-path `/q`). In `%test` the management interface and OIDC are disabled.

## Configuration

| Env var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod (Vault)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret — override in prod |
| (datasource URL) | `postgresql://localhost:5432/openbank_parties` | reactive + JDBC |
| (kafka) | `localhost:29092` | bootstrap servers |
| (oidc) | `http://localhost:8080/realms/openbank` | issuer |
| `OPENBANK_FLAGS_URL` | `http://localhost:8016` | flagd OFREP endpoint (fail-static) |
| `OPENBANK_FLAGS_TIMEOUT_MS` | `100` | flag resolution timeout |
| `OPA_URL` | `http://localhost:8181` | OPA sidecar |
| `AUTHZ_ENFORCE` | `false` | OPA advisory vs enforce (ADR-0034) |
| `BUILD_TIME` / `GIT_COMMIT` | `unknown` | build metadata in `/api/v1/info` |

Logs are JSON in non-dev profiles; OpenTelemetry OTLP export to `http://localhost:4317`. Security response headers (CSP, HSTS, X-Frame-Options, etc.) are set globally.

## Serverless tier (ADR-0057)

Workload tiering / scale-to-zero is governed by [ADR 0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md). party-service is a stateful, event-consuming identity service (it must be up to consume KYC/AML events and to be queried during account opening), so it belongs to an always-on tier rather than scale-to-zero. Confirm the exact tier label against the FinOps classifier (TBD — not pinned in this repo's service config).

## Health checks

- **Liveness** `/q/health/live` — JVM + ArC.
- **Readiness** `/q/health/ready` — DB connection + Kafka producer/consumer.

Flyway `connect-retries: 10` / interval `2S` covers DB-not-ready-at-boot.

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._

| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | `up{service="openbank-party-service"}` |
| Latency p95 GET | < 100 ms | `http_server_requests_seconds{quantile=0.95}` |
| Latency p95 POST create | < 300 ms | DB write + outbox insert |
| Outbox lag | < ~10 s (dispatcher polls every 5 s) | pending-row age |
| KYC/AML event lag | low single-digit seconds | consumer group lag |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox not draining
1. `SELECT count(*) FROM party_outbox WHERE status='PENDING'`.
2. Check Kafka reachability for `openbank.party.events`.
3. Check dispatcher logs: `kubectl logs -l app=party-service | grep PartyOutboxDispatcher`. The circuit breaker may be open — look for repeated `markFailed` + `last_error`.
4. Resolve the downstream/broker issue; the dispatcher retries automatically on the next 5 s tick.

### Party stuck in PENDING_KYC
A party only goes ACTIVE when **both** KYC=APPROVED and AML=CLEARED. Check `kyc_status` and `aml_status` on the row. If one terminal event was never received, confirm kyc-/aml-service emitted it (they are the source of truth and can replay — the consumer is poison-pill safe and acks bad events).

### Party stuck PENDING after both signals
Verify the consumed events used the exact recognised types (`KYC_CASE_APPROVED`/`KYC_CASE_REJECTED`; AML `newStatus/status` = `CLEARED`/`BLOCKED`). Unrecognised values are ignored by design.

### Duplicate-party 409 on create
Email is unique. A 409 means that email already exists — look it up with `GET /parties/search` or by email; do not retry blindly.

### Flyway checksum mismatch at start
Caused by a rewritten applied migration. Set `QUARKUS_FLYWAY_REPAIR_AT_START=true` in the gitops env, let it settle, then remove. Never edit an applied migration — fix forward (cf. V5→V6).

### Tax ID backfill stops before its first write

A run checks that a probe opens for the original party and fails authentication for another party.
If the key is missing or the service returns an ambiguous HTTP 400, the run stops before writing rows.
Check service availability, key configuration and access before retrying. Do not mark the rows as
verified by hand. During a run, five consecutive service failures stop the batch without refreshing
the success heartbeat. Use runbook 0038 to check the remaining rows before changing storage mode.

### A tax id cannot be encrypted or decrypted

`openbank_party_tax_id_request_failed_total` counts failed calls to the key service that a caller saw, by `operation`
(`seal`, `open`) and `reason`: `rejected` means that a stored ciphertext was refused for its own party, `unavailable`
that the service gave no usable answer. The alerts are `PartyTaxIdMismatch` and `PartyTaxIdEncryptionFailed`; runbook
0038 says what to do. The counters carry no party id.

## Deploy / release

- Per-service path-scoped CI (only builds when `openbank-party-service/**` changes).
- fast-jar Docker image (never uber-jar) via `openbank-infra/scripts/build-push-service.sh party`.
- Versioning is per-service SemVer; `version.txt` is owned by release-please (do not hand-bump). `openapi.yaml:info.version` is the independent API-contract axis (ADR-0048).

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Sandbox native MCP passkey age exceptions

The sandbox-only control defaults off. Enabled Party and Customer Edge deployments use the
72-hour rule unless Party confirms that the current customer is an active synthetic individual
and has an unexpired exception. An interactive administrator can record or revoke a rule in the
admin console. The minimum is one minute and an exception expires within 24 hours. Party stores
the operator, timestamp, reason and change together with the effective policy. Turning either
deployment control off restores the ordinary rule. Existing credential evidence, ownership,
cryptographic verification and the separate SCA device-age control still apply.

### MCP passkey age in the shared sandbox

Party owns the effective rule and its append-only administrator audit history. A staff administrator records a reason and an expiry at most 24 hours ahead. Revocation appends a record and takes effect immediately. The default is 72 hours and the configurable floor is one minute. WebAuthn signature verification and the independent SCA policy still apply.

Enable `PARTY_SANDBOX_MCP_NATIVE_AGE_POLICY` only in the shared sandbox. It defaults to false.

Both effective MCP age endpoints accept the verified Customer Edge service account with its operator realm role. An operator role by itself gives no access to either endpoint.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
