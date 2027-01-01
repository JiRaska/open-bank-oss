# Operations

## Build & run

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)

# Unit + integration tests
./gradlew :openbank-sdd-service:test

# Fast-jar build (never uber-jar — see CLAUDE.md GitOps rules)
./gradlew :openbank-sdd-service:quarkusBuild

# Dev mode (live reload; OIDC + scheduler tuned per %dev profile)
./gradlew :openbank-sdd-service:quarkusDev
```

The runtime is reactive (`io.smallrye.mutiny.Uni`), not Kotlin `suspend`.

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Endpoints & ports

| Path | Port | Purpose |
|---|---|---|
| `/api/v1/sdd/...` | 8129 | business REST API |
| `/api/docs` | 8129 | Swagger UI |
| `/api/v1/info` | 8129 | ServiceInfoResource (build metadata) — from `openbank-libs` |
| `/q/openbank/docs` | 8086 | **Docs-as-Service** (this documentation) |
| `/q/openapi` | 8129 | OpenAPI spec |
| `/q/health` | 8086 | liveness + readiness (SmallRye Health) |
| `/q/metrics` | 8086 | Prometheus (Micrometer) |

The **management interface** is enabled on a separate port: `management.port: 8086`, `root-path: /q`. The app HTTP port is **8129**.

## Configuration

| Setting | Default | Purpose |
|---|---|---|
| `quarkus.http.port` | `8129` | app port |
| `quarkus.management.port` | `8086` | management (health/metrics/docs) port |
| datasource reactive URL | `postgresql://localhost:5432/openbank_sdd` | PostgreSQL |
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB password — **MUST be overridden in prod (Vault, ADR-0017)** |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | OIDC client secret — **MUST be overridden in prod** |
| `quarkus.oidc.auth-server-url` | `http://localhost:8080/realms/openbank` | Keycloak issuer |
| Kafka topic (`sdd-events-out`) | `openbank.sdd.event` | outbox publish target |
| `openbank.outbox.poll-interval` | `5s` | dispatcher tick (also hard-coded `@Scheduled(every = "5s")`) |
| `openbank.sdd.expiry-cron` | `0 15 3 * * ?` | idle-expiry sweep schedule |
| `openbank.sdd.expiry.enabled` | `false` | idle-expiry kill switch; code default `false`, enabled per environment by `OPENBANK_SDD_EXPIRY_ENABLED` in the GitOps manifest |

The placeholders are dev-only; production must inject real secrets via Vault (ADR-0017). Logs are JSON in the default profile.

## Workload tier (ADR-0057)

`openbank-sdd-service` is **not** a money-path service and is **not** a regulator-mandated always-on service, so it does not require the T0 (always-on) floor. It is a synchronous request/response HTTP service with a transactional-outbox dispatcher:

- The outbox dispatcher is a **single writer** — `concurrentExecution = SKIP` plus the Deployment pinned to **`replicas: 1`** (ADR-0050 N4). Any scale-to-zero / autoscaling decision must preserve the single-writer guarantee (the `FOR UPDATE SKIP LOCKED` claim is the tracked refinement before multi-writer is allowed).
- Per ADR-0057 the **default for a new service is the lowest tier its trigger allows**; the exact tier is derived by the FinOps classifier from measured traffic, not hand-assigned here. (TBD — confirm the assigned tier in the gitops/classifier output.)

## Health probes

- **Liveness:** `/q/health/live` — JVM + ArC running.
- **Readiness:** `/q/health/ready` — datasource connectivity + Kafka producer.

`scheduler.enabled` is false under `%test` so the integration test drives the outbox dispatch explicitly and never races assertions (ADR-0050).

## SLO (targets)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target | Measurement |
|---|---|---|
| Availability | 99.9% | Prometheus `up{service="openbank-sdd-service"}` |
| Latency p95 (authorise / lifecycle) | < 150 ms | `http_server_requests_seconds{quantile=0.95}` |
| Outbox lag | < 10 s | age of the oldest `PENDING`/`FAILED` row |
| Error rate | < 0.1% 5xx | `http_server_requests_seconds_count{status=~"5.."}` |

## Runbooks

### Outbox lag growing

1. Count backlog: `SELECT status, count(*) FROM sdd_outbox GROUP BY status;`
2. Look for `DEAD` rows (poison): `SELECT event_id, event_type, attempt_count, last_error FROM sdd_outbox WHERE status='DEAD';` — these are parked at `MAX_ATTEMPTS` (10) and never re-dispatched. Investigate `last_error`; requeue manually only after fixing the cause (set `status='PENDING'`, `attempt_count=0`).
3. Check Kafka reachability and the `sdd-service` dispatcher logs (`grep SddOutboxDispatcher`); the circuit breaker may have opened.
4. Confirm exactly one replica is running (`replicas: 1`) — multiple writers would double-publish.

### Illegal transition (409) reported by a caller

Symptom: `409 Conflict`, body `Illegal mandate transition`. Cause: the caller attempted an op the state machine forbids (e.g. confirm an already-ACTIVE mandate, suspend a SUSPENDED one, amend a terminal/pending mandate). Action: `GET /mandates/{id}` to read the current `status`; the client should branch on it.

### Idle-expiry sweep

The `MandateExpiryScheduler` sweep marks `ACTIVE`/`SUSPENDED` mandates idle for ≥36 months as `EXPIRED` on `openbank.sdd.expiry-cron`. The code default of `openbank.sdd.expiry.enabled` is `false`; each environment turns it on with `OPENBANK_SDD_EXPIRY_ENABLED: "true"` in `openbank-infra/gitops/components/sdd/sdd-service.yaml`. **Kill switch:** set that env var to `"false"` (a manifest change, no code revert); mandates already expired stay `EXPIRED`.

- Each mandate is expired in its own transaction, and that transaction also writes an `sdd.mandate.expired.v1` event (same envelope as the other `sdd.mandate.*.v1` events) to the outbox, so downstream consumers learn of every expiry.
- One failing mandate is logged and counted, and the sweep goes on with the rest; that mandate stays live and is retried on the next run.
- Metrics: `openbank.sdd.mandate.expiry.expired` and `openbank.sdd.mandate.expiry.failed` (counters), plus workflow liveness `sdd-mandate-expiry`. Alert on a non-zero `failed` rate.
- The pure date arithmetic (`MandateLifecycle.isIdle`) is unit-tested independently of the cron; `MandateExpirySchedulerVertxContextIT` drives the real cron.

## Deploy / release

- Per-service CI builds a fast-jar and a container image (host-side `quarkusBuild`, not in-Docker Gradle — see CLAUDE.md GitOps rules).
- **Release** is automatic via release-please from Conventional Commits (scope `sdd`). Do not hand-edit `version.txt` / `CHANGELOG.md`. `version.txt` is currently `0.2.0`; `quarkus.application.version` in `application.yaml` is `0.1.1` (a known drift — these are reconciled by the `bump` skill on the next change).
- **Flyway** runs at start (`migrate-at-start: true`); `validate-on-migrate` is off and connection retries are configured for cold-start ordering against the DB.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Collection debit booking

The collection-debit consumer books the debit through the shared `TransactionClient` facade of the generated `openbank-client-transaction` module (ADR-0319). Only a readable COMPLETED transaction counts as debited; any other 2xx state (FAILED, in progress, unreadable) is thrown as completion-uncertain and retried with the same idempotency key. A 409 is an idempotent success, except `IDEMPOTENCY_KEY_REUSED` (the key holds a different request), which is treated as a refusal and dead-lettered. A refusal (400/422) throws `SddDebitFailedException` so the event reaches the DLQ. Any other answer or a dropped connection is thrown and retried with the same idempotency key. No configuration changed.

Before retry logging, completion-uncertain exceptions retain only their controlled status and discard body-binding causes that can contain provider payloads. Retry counts and original idempotency keys remain unchanged. Other exception logging and the shared response-close logger remain outside this bounded guarantee.

## Test coverage floor

`koverVerify` enforces a LINE coverage floor of 40%, the money-path baseline in `rules.yaml: coverage.money_path_floor` (raised from 38 in #13144). Measured coverage on 2026-10-31 was 78.8% (472/599 lines). The floor is ratchet-only.

## API identity on the mTLS listener

In production, `/api/*` accepts only bearer authentication, on both the plain HTTP listener and the client-authenticated mTLS listener, and requires an authenticated caller. A trusted client certificate is required for the TLS handshake on the mTLS listener but is transport authentication only: it cannot replace the caller's OIDC bearer token, so a certificate without a bearer receives HTTP 401. `GET /api/v1/info` and `GET /api/v1/config` remain public metadata. Route roles and OPA still decide what an authenticated caller may do. `SddListenerAuthParityIT` uses the production listener shape and verifies over real HTTP that a certificate-only request receives 401.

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
