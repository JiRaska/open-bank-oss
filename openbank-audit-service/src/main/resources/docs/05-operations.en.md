# Operations

## Build

```
./gradlew :openbank-audit-service:build           # compile + test
./gradlew detekt ktlintCheck koverVerify build    # the local gate before a PR
```

Build is fast-jar (never uber-jar — see root CLAUDE.md GitOps rules). Generic image build via `openbank-infra/scripts/build-push-service.sh openbank-audit-service` (host-side `quarkusBuild`, then Docker COPYs `quarkus-app/`).

- **Release axis:** `version.txt` (currently `0.3.0`), owned by release-please from Conventional Commits — do not hand-edit.
- **API axis:** `openapi.yaml: info.version` (`1.0.0`); major == `openbank.api.version` == `/api/v1` (ADR-0048).

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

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
| Audit anchors (ADR-0031 D5, ADR-0403 D5) | `signer` hmac (dev) / kms; `format` `classical` (default) or `dual` (ECDSA + ML-DSA-87). `dual` needs a fresh classical key in `kms-key-id` listed in `dual-required-key-ids`, the old key in `legacy-kms-key-id`, and `ml-dsa-kms-key-id`; `signing-required` must be `true`; `ml-dsa-trusted-key-ids` keeps retired ML-DSA keys verifiable and is required once any dual anchor exists | `openbank.audit.anchor.*` (`AUDIT_ANCHOR_*` env) |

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

## Independent anchor attestation

The weekly/manual workflow exports at most 200 recent anchors through the mTLS listener using the dedicated `github-audit-anchor-attestation` client and `audit.anchors.export`, then verifies them with public keys obtained directly from AWS KMS. The full provisioning and evidence procedure is in [Independent audit-anchor verification](../../../../docs/runbooks/0014-independent-audit-anchor-verification.md#8-ci-attestation--the-verifier-against-a-live-export).

**Live status: not verified.** AWS OIDC/IAM, Keycloak and certificate provisioning, deployed authorization/network checks, the initial exact-commit run and post-rotation/revocation evidence have not been completed. Offline tests, security approval and the presence of the workflow do not establish live verification, deployment or regulatory assurance.

## API identity on the mTLS listener

The audit API uses bearer authentication on both HTTP and mTLS listeners in production. A trusted client certificate is required for the TLS handshake but cannot replace the caller's bearer token. Missing bearer credentials return HTTP 401; route roles and OPA still decide what an authenticated caller may read. The listener parity test reads the production listener configuration and verifies no-certificate, certificate-only and valid-bearer requests over real HTTP.

## Treasury payments and bank-own transfers in the audit stream

The consumer also subscribes to `openbank.treasury.payments` (bank-own payment releases, attributed
to treasury-service) and `openbank.swift.institution-transfers` (bank-own transfer status:
ACCEPTED, SENT, SETTLED, REJECTED, attributed to swift-service). Both are money-path topics. A new
topic has no committed offset, so the first subscription reads it from its retention start.

## TPP register changes in the audit stream

`openbank.psd2.payment.events` carries every step of a third-party payment (`PSD2_PAYMENT_*`): TPP, consent,
approval and resulting payment, attributed to psd2-service.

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

`AgentAuditConsumer` acknowledges a record only after the audit store has committed it. On failure it NACKs rather than rethrowing, because this handler uses manual acknowledgment and a rethrown exception would cancel the Kafka source instead of parking the record. The channel's `failure-strategy` is `delayed-retry-topic` (see below), with records that exhaust their retries, and poison, parked on `openbank.dlq.audit.agent-audit-events-in`. A redelivery of an event id that is already stored is de-duplicated. `AgentAuditKafkaPersistenceIT` proves persistence of a sample event, the DLQ path and recovery against a real broker and PostgreSQL.

Both audit channels use SmallRye's `delayed-retry-topic` failure strategy. A persist failure caused by unavailable infrastructure (a closed reactive connection pool during shutdown (`HR000092`), a refused connection, or a Postgres shutdown or connection SQLSTATE) is NACKed without a topic override. The strategy re-publishes it to the next retry topic (`openbank.retry.audit.<channel>_retry_10000`, `_60000`, `_600000`; the last one repeats), acks the original so the source partition keeps moving, and consumes it again after the delay. No pod restart is involved. After 25 retries, or 4 hours from the record's first processing (`delayed-retry-topic.timeout`), the record goes to the channel's DLQ. Any other failure is poison: it is NACKed with the DLQ topic as an override and goes straight to the DLQ without retries. Classification is by exception type and SQLSTATE only (`TransientInfrastructureFailure` in libs-runtime), never by message text. The retry topics are declared in `components/kafka/kafka-retry-topics.yaml`, and the `audit-service` KafkaUser holds Read, Write and Describe on the `openbank.retry.audit.` prefix. The 4-hour cap was chosen to cover a realistic database outage (failover, restore); an outage longer than that lands records in the DLQ, and the runbook below replays them.

#### Replaying dead-lettered audit records

Records reach a DLQ either as poison or because a store outage outlasted the retry cap. Once the cause is fixed, replay them onto the source topic. Replay is idempotent: `agent-audit-events-in` stores by the producer `eventId`, and `audit-events-in` by the `ce-id` header (or the original record address when the producer sent no `ce-id`). Headers must therefore travel with the record. A legacy record without `ce-id` gets a NEW identity on replay, so check for an existing row before replaying it.

```bash
# 1. Inspect first, without committing offsets (one record per line: headers, key, value).
kafka-console-consumer.sh --bootstrap-server "$BROKER" --consumer.config client.properties \
  --topic openbank.dlq.audit.agent-audit-events-in --from-beginning --timeout-ms 10000 \
  --property print.headers=true --property print.key=true --property key.separator=$'\t' \
  --property headers.separator=, > dlq-agent.tsv

# 2. Replay onto the source topic, preserving key and headers.
kafka-console-producer.sh --bootstrap-server "$BROKER" --producer.config client.properties \
  --topic openbank.agent.audit.events \
  --property parse.headers=true --property parse.key=true --property key.separator=$'\t' \
  --property headers.delimiter=$'\t' --property headers.separator=, < dlq-agent.tsv
```

This is safe for `openbank.agent.audit.events` because audit-service is its only consumer (agent-service and flaky-test-hunter only produce to it). Do NOT replay `openbank.dlq.audit.audit-events-in` the same way: the legacy channel subscribes to shared domain topics (ledger, payments, …), and republishing onto them re-triggers every other consumer of those topics. Legacy DLQ records need a targeted replay that reaches audit-service only, which does not exist yet (#17809). Records that land in the DLQ again after a replay are genuine poison.

## External producer watermark for legal admin elevations

The production-enabled `admin-elevation-audit-in` channel (`AUDIT_ADMIN_ELEVATION_KAFKA_ENABLED`) consumes `openbank.legal.admin-elevation.audit-chain`. `AdminElevationAnchorService` accepts a payload of at most 16,384 characters with exactly 14 fields. It strictly requires `producer` and `sourceService` to be `legal-process-service`, `eventType=ADMIN_ELEVATION_AUDIT_COMMITTED`, `schemaVersion=1`, `aggregateType=LEGAL_ADMIN_ELEVATION`, canonical UUIDs, a positive `seq`, and lowercase 64-character hexadecimal `prevHash` and `hash` values.

`PanacheAdminElevationWatermarkStore` records the external producer watermark in `audit_producer_watermark`, keyed by producer. While holding the row's `FOR UPDATE` lock, it accepts only the next sequence (`seq=current+1`) with the matching `previousHash`, or an exact redelivery of any link it already accepted (same sequence, previous hash, hash and event id), which changes nothing. `audit_producer_commitment` keeps every accepted link for that comparison; a different link at a used sequence is refused. The audit entry, watermark and commitment are written atomically in one transaction. `audit_producer_commitment` is append-only: the database refuses UPDATE, DELETE and TRUNCATE with an error. Do not edit either table manually.

Operators with `ROLE_API` and OPA permission `audit.producer.watermark.inspect` can inspect the committed position through `GET /api/v1/audit/producer-watermarks/legal-process-service`; the response is `{seq,hash}`. Only that producer is exposed, and an absent watermark returns 404. Consumption acknowledges a record only after success. `nackRouted` sends only transient infrastructure failures through the delayed-retry schedule (10 s, 60 s and 600 s, up to 25 retries or 4 hours) and then to the DLQ `openbank.dlq.audit.admin-elevation-audit-in`. Validation errors, poison payloads and other non-transient failures are NACKed with that DLQ as the topic override and go directly to it without those retries.

This watermark is external database evidence of the legal-process producer's hash-chain position. It is not a KMS signature or an attestation of the complete audit chain.

## KMS-backed audit-chain attestation

`AuditAnchorService` creates checkpoints of the complete audit hash chain, by default 30 seconds after startup and then every hour. An empty chain produces no anchor. The checkpoint digest covers the entry and head hashes, entry count, status and time. `signer=hmac` is for development only; production attestation uses `signer=kms` with a dedicated asymmetric key identified by `kms-key-id`.

With `signing-required=true`, a signing failure prevents the checkpoint from being persisted. If signing is not required, an unsigned checkpoint is diagnostic only and is not an attestation. Verification recomputes the digest, verifies the configured classical and ML-DSA signatures, and compares the attested head with the live chain. A historical key missing from the trusted set makes that verification unverifiable; it is not a successful verification.

`format=dual` requires `signing-required=true`, a fresh classical key, a different `legacy-kms-key-id`, a different ML-DSA-87 key in `ml-dsa-kms-key-id`, and `dual-required-key-ids` containing the current classical key. Before persistence, the ML-DSA signature is verified locally against the trusted public key. Keep retired verification keys in `ml-dsa-trusted-key-ids` so historical dual anchors remain verifiable.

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

Operational resilience events use a separate consumer channel on
`openbank.operational-resilience.events`. It is disabled until the Kafka topic, its
permissions, and audit operations are provisioned. The consumer accepts
`entity-grant.proposed`, `entity-grant.approved`, `entity-grant.revoked`,
`bia.submit`, `bia.approve`, `bia.supersede`, `arrangement.submit`,
`arrangement.approve`, `arrangement.activate`, `arrangement.terminate`,
`RegimeActivationProposed`, `RegimeActivationApproved`, `RegimeActivationExecuted`,
and `RegimeEvaluationRecorded`. A BIA event must include `assessmentId` equal to
`aggregateId`, plus `revision`, `entityId`, `establishmentId` and `action`.
`bia.supersede` records that an approved revision was replaced and carries
`action=SUPERSEDE`. An arrangement event must include `arrangementId` equal to
`aggregateId`, plus `revision`, `entityId`, `establishmentId` and `action`.
The consumer persists the verbatim payload before acknowledging the record. A
redelivery of the same event id is accepted only when the event type and payload
match; a conflicting replay is rejected. A published message alone does not
establish that the audit store received it; reconciliation is required.

Transient operational-resilience audit ingestion errors enter delayed retry topics; malformed
records are quarantined in the dedicated dead-letter topic. Operators must monitor retry and
DLQ backlog, repair the cause, and replay quarantined records with their original event IDs.
Kafka delivery or outbox SENT status does not establish a durable audit receipt.
