# Data

This page currently documents only the outbox lifecycle; the rest of the data model is not yet written up.

## Outbox retention (SENT rows)

`fraud_outbox` is a delivery buffer, not a record. Rows that reached the broker (`status = 'SENT'`) are deleted once their `sent_at` is older than `openbank.outbox.retention.sent-days` (default **7**), by libs-runtime's shared `OutboxSentRetentionJob` (ADR-0329, ADR-0327 D8). The repository is the kernel `AbstractPanacheOutboxRepository` (ADR-0327 phase 2), whose `purgeSent` the job calls.

## Outbox dispatch (kernel repository)

`FraudOutboxRepositoryImpl` extends libs-runtime's `AbstractPanacheOutboxRepository`. The claim takes only the oldest in-flight row of each party (`aggregate_id`), so `fraud.hold_changed` events of one party stay in order across replicas. A failed row parks that party until its retry. Retries back off exponentially via `next_attempt_at` and go DEAD after the shared attempt limit. `V11__outbox_v2.sql` adds the column and two partial indexes, `ix_fraud_outbox_claim` and `ix_fraud_outbox_inflight_aggregate`.

- Runs nightly (`openbank.outbox.retention.cron`, default `0 17 3 * * ?`) on every replica; each delete is bounded (`batch-size` 5 000, at most `max-batches` 200 per run), so a long-unpurged table drains over several nights.
- PENDING, FAILED, DISPATCHING and DEAD rows are never touched — DEAD rows are the producer-side DLQ.
- Replaying an event older than the window comes from the Kafka topic or audit-service, not from this table.
- Signals: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total`, and workflow liveness `outbox-sent-retention`.
- Opt-out: `openbank.outbox.retention.enabled=false` (logs a WARN at boot). Don't lower `sent-days` below what any reader of SENT rows needs.

## Kafka consumer group override

The consumer group id, offset reset and dead-letter topic for fraud-service channels are deliberately not YAML keys in `application.yaml`; they come from `fraud-service-msg-override.yaml`, loaded through `QUARKUS_CONFIG_LOCATIONS`. The reference pattern is card-issuance-service's `party-events-in` channel, which the `application.yaml` comment now cites. This is a comment and documentation change only; no configuration value or runtime behaviour changes.

## Shared verdict type (ADR-0353)

`FraudVerdict` is declared once in `openbank-libs-fincrime` and shared with the payment rails. Its `UNKNOWN` value is what a consumer reads when an answer cannot be parsed; this service never produces it. A `RuleHit` rejects it, and `POST /api/v1/fraud/score` answers 500 rather than emit it. The verdicts stored in `fraud_scores.verdict` and returned on the wire remain `ALLOW`, `CHALLENGE`, `REVIEW` and `DECLINE`.

## Test profile: outbox channel disabled

Under the `%test` profile the `fraud-outbox-out` outgoing channel is disabled next to the already-disabled `transaction-signal` consumer and `dispatch-enabled=false`, so integration tests boot without a broker. Production and dev configuration are unchanged: the dispatcher and channel stay enabled there.

### Count-pack SHADOW epoch evidence

The SHADOW ledger stores the signed envelope, proposal ID, artifact lineage and effective
time in immutable rows. The epoch primary key admits one writer per epoch and the
predecessor key forbids a gap, so competing proposals cannot both land, and repeating the
exact signed envelope replays its original record.
A rollback appends a new independently signed epoch referencing the earlier artifact.

Readers choose the epoch effective at the evaluation time and reverify its signed envelope
before obtaining a request pin. The ledger is separate from the live threshold-set table.
The V12 rollback leaves evidence rows in place and stops the shadow reader.

The stored envelope may also carry an optional ML-DSA-87 signature half over the same signing
input as the Ed25519 signature (ADR-0403 D3 step 1). It is kept inside `envelope_json`, so no
schema change is needed. An envelope without the half keeps its original digest unchanged.
When the half is present the reader verifies it with the trusted ML-DSA-87 key and fails
closed: a dual envelope with no trusted key, or with an invalid half, is rejected rather than
pinned. No publisher signs the second half yet.

## Payee history: keyed counterparty pseudonym (ADR-0377 D3)

`POST /api/v1/fraud/score` accepts an optional `counterparty` object (`scheme` is `IBAN` or `DOMESTIC_ACCOUNT`, plus `value`; API contract 1.4.0). The service never stores the raw value: it keys it with HMAC-SHA-256 under `openbank.fraud.counterparty-hmac.key` and writes `cp2:<keyId>:<hex>` (key id from `openbank.fraud.counterparty-hmac.key-id`) into `payee_history.payee_identifier`, then drops the raw identifier.

- **Classification.** A `cp2:` value is a keyed pseudonym. Whoever holds the key can re-identify it, so it is still personal data under GDPR and is handled as such.
- **Schema.** `V13__payee_history_counterparty_ref_width.sql` widens `payee_identifier` from `VARCHAR(64)` to `VARCHAR(128)` so the pseudonym fits. The change is metadata-only; the existing primary key `(account_id, payee_identifier)` still serves the lookup. Older UUID-keyed rows are untouched.
- **When a payee becomes established.** A payee is recorded only when the verdict is `ALLOW`; a challenged, reviewed or declined payment does not make the payee count as known.
- **Missing key.** Without a key the payee signal is unavailable: there is no unkeyed fallback, the service logs one warning at startup and counts each affected request in `openbank.fraud.counterparty.key.missing`.
- **Retention.** Unchanged by this feature: pseudonym rows follow the same retention as the rest of `payee_history`.

## Reactive PostgreSQL and signed epoch serialization

The payee-history, velocity-aggregate and shadow-epoch stores use Vert.x `Pool` under Quarkus 4. The shadow-epoch store and every other CDI-injected mapper use the container's Jackson 3 mapper type. Neither change alters the SQL statements, signed envelope, event payloads or persistence schema.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.
