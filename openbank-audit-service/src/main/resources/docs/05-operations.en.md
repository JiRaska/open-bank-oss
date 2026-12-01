# Operations

## Build

```
./gradlew :openbank-audit-service:build           # compile + test
./gradlew detekt ktlintCheck koverVerify build    # the local gate before a PR
```

Build is fast-jar (never uber-jar — see root CLAUDE.md GitOps rules). Generic image build via `openbank-infra/scripts/build-push-service.sh openbank-audit-service` (host-side `quarkusBuild`, then Docker COPYs `quarkus-app/`).

- **Release axis:** `version.txt` (currently `0.3.0`), owned by release-please from Conventional Commits — do not hand-edit.
- **API axis:** `openapi.yaml: info.version` (`1.0.0`); major == `openbank.api.version` == `/api/v1` (ADR-0048).

## Runtime configuration

| Concern | Value | Source |
|---|---|---|
| App HTTP port | `8113` | `quarkus.http.port` |
| East-west mTLS port | `8443` (private-CA cert `audit-service-internal-tls`, client certificate required; `%prod` only) | `QUARKUS_HTTP_SSL_*` env, `quarkus.http.ssl.client-auth` (build time) |
| Management port | `8085`, root-path `/q` | `quarkus.management.*` |
| Datasource | `postgresql://localhost:5432/openbank_audit` | `quarkus.datasource` |
| Flyway | `migrate-at-start: true`, 10 connect retries | `quarkus.flyway` |
| Kafka bootstrap | `localhost:29092` (local) | `quarkus.smallrye-reactive-messaging.kafka` |
| Inbound channel | `audit-events-in`, group `audit-service`, `auto.offset.reset=earliest` | `mp.messaging.incoming` |
| OIDC | `…/realms/openbank`, client `openbank-services` | `quarkus.oidc` |
| OTel | OTLP `http://localhost:4317` | `quarkus.otel` |
| Rate limit | enabled, max 200 concurrent | `openbank.rate-limit` |

The 8443 listener exists for lending-service's evidence-bundle read (#11900), which carries a person's bearer token; HTTP/8113 stays for existing callers and the probes (`quarkus.http.insecure-requests: enabled`).

Secrets (`POSTGRES_PASSWORD`, `OIDC_CLIENT_SECRET`) carry `CHANGE_ME_LOCAL_DEV_ONLY` placeholders; production injects real values (Vault, ADR-0017). Never ship the placeholders.

## Serverless / workload tier (ADR-0057)

audit-service is an event consumer with a steady, low-latency ingest obligation and a 10-year durability mandate. It is **not** a good scale-to-zero candidate: a cold consumer would lag the audit stream and risk missing/ delaying regulated evidence. Classify it as an **always-on (warm) tier** workload under [ADR-0057](../../../../docs/adr/0057-scale-to-zero-workload-tiers-and-finops-classifier.md); the read API alone could tolerate scale-down, but the Kafka consumer should stay resident. (Exact tier label is set in the FinOps classifier config, not in this service.)

## Health probes

SmallRye Health is on the management port:

- **Liveness:** `GET :8085/q/health/live`
- **Readiness:** `GET :8085/q/health/ready` — includes datasource and Kafka connectivity.

Metrics: `GET :8085/q/metrics` (Prometheus). Docs: `:8085/q/openbank/docs` (this documentation). Tracing: OTLP to the collector.

## SLO

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Indicator | Objective (proposed) |
|---|---|
| Ingest lag (event → persisted) | p99 < 5 s under nominal load |
| Read API latency `GET /entries/{id}` | p99 < 300 ms |
| Availability (read API) | 99.9% |
| Durability (no lost audit events) | 100% — backed by `earliest` replay + immutable store |
| RTO / RPO | RTO 15 min / RPO 0 for committed rows (Kafka replay covers in-flight) |

## Runbooks

### Consumer lag / events not appearing
1. Check readiness on `:8085/q/health/ready` (Kafka up?).
2. Inspect consumer group `audit-service` lag on the broker.
3. Logs are JSON (`quarkus.log.console.json`); `AuditConsumer` logs `Failed to record audit entry` with the first 200 chars of any poison payload — search for it. Poison messages are swallowed (offset advances), so persistent gaps point to a parse/DB failure, not back-pressure.
4. To backfill after an outage, the consumer's `auto.offset.reset=earliest` plus topic retention determines replay reach.

### DB / migration issues
- `migrate-at-start` runs Flyway on boot. On a checksum mismatch (a migration changed after apply), set `QUARKUS_FLYWAY_REPAIR_AT_START=true` temporarily, then remove once the DB is settled (root CLAUDE.md Flyway rule). Never rewrite an applied migration.
- `relation "<table>_seq" does not exist` ⇒ V4 sequences missing; re-run migrations.

### Immutability surprise
- An `UPDATE`/`DELETE` against `audit_entries` returning "0 rows affected" is **expected** — the `DO INSTEAD NOTHING` rules silently no-op. Do not attempt to "fix" data in place; append a compensating entry instead.

## Deploy

GitOps via ArgoCD (manifests in `gitops/`). On merge-conflict for image tags, take `--ours` for image lines (root CLAUDE.md). Commits must be signed with the GPG-registered email.

## ČNB policy-rate evidence

The audit consumer subscribes to `openbank.fx.cnb-policy-rate.published` alongside the existing FX topics. Keep this topic in the configured `audit-events-in` subscription when changing the consumer list: a newly published or revised policy-rate fact then has the same retained audit path as other business events. If records are absent, inspect the audit consumer group's lag and the topic's retention before replay.

## API identity on the mTLS listener

The audit API uses bearer authentication on both HTTP and mTLS listeners in production. A trusted client certificate is required for the TLS handshake but cannot replace the caller's bearer token. Missing bearer credentials return HTTP 401; route roles and OPA still decide what an authenticated caller may read. The listener parity test reads the production listener configuration and verifies no-certificate, certificate-only and valid-bearer requests over real HTTP.

## Treasury payments and bank-own transfers in the audit stream

The consumer also subscribes to `openbank.treasury.payments` (bank-own payment releases, attributed
to treasury-service) and `openbank.swift.institution-transfers` (bank-own transfer status:
ACCEPTED, SENT, SETTLED, REJECTED, attributed to swift-service). Both are money-path topics. A new
topic has no committed offset, so the first subscription reads it from its retention start.

## TPP register changes in the audit stream

The consumer also subscribes to `openbank.tpp.registry.event` (`TPP_REGISTERED` / `TPP_BLACKLISTED`, attributed
to tpp-registry-service). The audit KafkaUser holds Read on the topic. A new subscription has no committed offset,
so the first one reads the topic from its retention start (#13177).

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`) or the management interface (`quarkus.management.*`: enabled, port 8085, host 0.0.0.0, root path `/q`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Kafka consumer group override

The consumer group id and offset reset for this service's Kafka channels are not set as YAML keys in `application.yaml`, because SmallRye Config quotes dotted leaf keys and the connector never reads them. They are supplied by a properties-file override ConfigMap loaded through `QUARKUS_CONFIG_LOCATIONS`. The reference pattern for this is card-issuance-service's `party-events-in` channel; the `application.yaml` comments point at it. This is a documentation and comment change only. No configuration value or runtime behaviour changes.

## Agent provenance stream (D5)

The `agent-audit-events-in` channel consumes `openbank.agent.audit.events`, the AI-attribution events that agent-service produces, and appends them to the audit store. The deployed Deployment sets `AUDIT_AGENT_AUDIT_KAFKA_ENABLED=true`; the baked `application.yaml` default stays `false`, so local runs and tests without a broker remain fail-closed. The consumer group is `audit-service-agent-provenance` and the offset reset is `earliest`, both supplied by the properties-file override ConfigMap described above.

`AgentAuditConsumer` acknowledges a record only after the audit store has committed it. On failure it NACKs rather than rethrowing, because this handler uses manual acknowledgment and a rethrown exception would cancel the Kafka source instead of parking the record. The channel's `failure-strategy` is `dead-letter-queue`, with records parked on `openbank.dlq.audit.agent-audit-events-in`. A redelivery of an event id that is already stored is de-duplicated. `AgentAuditKafkaPersistenceIT` proves persistence of a sample event, the DLQ path and recovery against a real broker and PostgreSQL.

A persist failure caused by the infrastructure being unavailable — a closed reactive connection pool during shutdown (`HR000092`), a refused connection, or a Postgres shutdown/connection SQLSTATE — is NOT dead-lettered. Both audit consumers leave such a record un-acked, so the throttled commit strategy never commits past it; the channel then reports unhealthy on `/q/health/live` and the pod restarts (or, at shutdown, the partition moves) and the record is redelivered from the last committed offset. Records after it are replayed too and de-duplicated by entry id. The hold is bounded by the record's Kafka timestamp: once a record is older than `openbank.audit.transient-hold-max-age` (default `PT30M`) it is dead-lettered like any other failure, and a record with no Kafka metadata is never held. Classification is by exception type and SQLSTATE only (`TransientInfrastructureFailure` in libs-runtime), never by message text.
