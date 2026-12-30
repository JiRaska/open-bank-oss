# Data

## Datastore

- **Engine:** PostgreSQL (reactive `pg-client` for the app path, JDBC for Flyway).
- **Database:** `openbank_audit`.
- **Schema:** tables live in the `public` schema (grants are issued `IN SCHEMA public`).
- **Hibernate:** `database.generation = none` — the schema is owned by Flyway, never auto-generated.

> Note: the curatorial `governance.yaml` declares `primaryDatastore: PostgreSQL` / `databaseName: openbank_audit`, matching the running code.

## Flyway migrations

| Migration | Purpose |
|---|---|
| `V1__create_audit.sql` | Creates `audit_entries` (BIGSERIAL `id` PK, unique `entry_id` UUID, event/aggregate/actor/payload columns) and lookup indexes on `aggregate_id`, `event_type`, `occurred_at DESC`, partial index on `actor_id`. Grants on `public`. |
| `V2__compliance_fields.sql` | EBA ICT + GDPR enrichment: adds `session_id`, `user_agent`, `ip_address`, `data_sensitivity` (default `INTERNAL`), `retention_until`, `is_security_event` (default `FALSE`), `risk_score`. Adds security/session/retention indexes. **Installs immutability:** `RULE no_update_audit DO INSTEAD NOTHING` and `RULE no_delete_audit DO INSTEAD NOTHING`. Backfills `retention_until` and installs `trg_audit_retention` BEFORE INSERT trigger (`occurred_at + 10 years`). |
| `V3__create_audit_outbox.sql` | Creates `audit_outbox` (BIGSERIAL `id` PK, unique `event_id` UUID, `aggregate_id`, `event_type`, `payload`, `status`, `attempt_count`, `sent_at`, `last_error`, timestamps) plus `(status, created_at)` and `aggregate_id` indexes. **Removed by V16** — see below. |
| `V4__hibernate_sequences.sql` | Creates `audit_entries_seq` and `audit_outbox_seq` (`INCREMENT BY 50`) required by PanacheEntity id allocation. Rollback: `DROP SEQUENCE audit_entries_seq, audit_outbox_seq;`. |
| `V16__drop_audit_outbox.sql` | Drops `audit_outbox` and `audit_outbox_seq` — the transactional-outbox apparatus built on top of it had zero writers anywhere in the service (#5126). Rollback recreates the table/indexes/sequence as of V8 (see the migration's own comment). |
| `V17__widen_audit_identity_columns.sql` | Widens `event_type`, `aggregate_id`, `actor_id`, `source_service`, `correlation_id` and `session_id` on `audit_entries` from `VARCHAR(100)` to `VARCHAR(512)`, so a long producer value is stored verbatim instead of failing the INSERT and dead-lettering. Metadata-only: no table rewrite, and every stored `record_hash` is untouched. Rollback: forward-only once a row exceeds 100 characters. |
| `V18__audit_anchor_ml_dsa.sql` | ADR-0403 D5: adds nullable `ml_dsa_signature` and `ml_dsa_key_id` to `audit_anchor` (the ML-DSA-87 half of a dual-signed anchor), paired by the CHECK `audit_anchor_ml_dsa_pair`. Existing anchors are untouched and keep verifying unchanged. Rollback: drop both columns, safe only while no dual anchor has been captured. |

## Tables

### `audit_entries` (append-only, immutable)

| Column | Type | Notes |
|---|---|---|
| `id` | BIGSERIAL PK | Surrogate; ids allocated from `audit_entries_seq` |
| `entry_id` | UUID, unique, not null | Logical entry id (exposed in API) |
| `event_type` | VARCHAR(512) | Producer event name |
| `aggregate_type` | VARCHAR(50) | ACCOUNT / PARTY / TRANSACTION / CONSENT / KYC_CASE / UNKNOWN |
| `aggregate_id` | VARCHAR(512) | Indexed; primary query key |
| `actor_id` | VARCHAR(512), null | Who triggered the event |
| `actor_type` | VARCHAR(50), null | Actor classification |
| `payload` | TEXT, not null | Original event JSON, verbatim |
| `source_service` | VARCHAR(512) | Originating service |
| `correlation_id` | VARCHAR(512), null | Trace correlation |
| `occurred_at` | TIMESTAMPTZ | Business time — real only when `occurred_at_source = 'EVENT'` |
| `recorded_at` | TIMESTAMPTZ, default NOW() | Ingest time |
| `occurred_at_source` | VARCHAR(8), null | (V11) `EVENT` = producer sent `occurredAt`; `INGEST` = it did not, so `occurred_at` is ingest time (an upper bound); NULL = pre-V11 row, treat as `INGEST` |
| `session_id` | VARCHAR(512), null | (V2) |
| `user_agent` | VARCHAR(500), null | (V2) |
| `ip_address` | VARCHAR(45), null | (V2) — IPv4/IPv6 |
| `data_sensitivity` | VARCHAR(20), default INTERNAL | (V2) PUBLIC/INTERNAL/CONFIDENTIAL/RESTRICTED |
| `retention_until` | TIMESTAMPTZ | (V2) trigger-set to occurred_at + 10y |
| `is_security_event` | BOOLEAN, default FALSE | (V2) SIEM hint |
| `risk_score` | SMALLINT, null | (V2) |

**Immutability:** PostgreSQL `DO INSTEAD NOTHING` rules silently discard any `UPDATE`/`DELETE`. The trail is physically append-only; correction is by appending a new compensating entry, never by editing.

For SEPA Instant outbox events, the audit entry uses the Kafka `ce-id` header as its stable
identity when the payload has no event ID. A retry at another Kafka offset therefore reuses
the same `entry_id`. The consumer accepts an identical redelivery, ignoring only the new
ingest timestamp, and rejects the same ID with different persisted evidence.

## PII & data classification

The audit trail stores the **verbatim payload** of every upstream event, so it transitively contains whatever PII the producers emit (account ids, IBANs, party ids, possibly transaction detail). Additional directly-personal fields captured at this layer:

| Field | Classification | Handling |
|---|---|---|
| `ip_address` | personal data (GDPR) | retained under the audit retention regime |
| `user_agent` | personal data (GDPR) | retained under the audit retention regime |
| `actor_id` / `session_id` | identifying | links action to a person |
| `payload` | mixed, up to RESTRICTED | classified per `data_sensitivity`; treat as the most sensitive field present |

See [06 — Compliance](./06-compliance.md) for the lawful-basis and erasure analysis (erasure is overridden by the AML/EBA retention obligation).

## Staff access to party personal data

Audit-service consumes `PARTY_PII_REVEALED` from `openbank.party.audit`. Party-service
waits for Kafka to acknowledge the record before returning unmasked fields to an authorized
staff member. The payload has the event ID, party ID, staff subject identifier, purpose and
event time. It carries no revealed values. The party-service KafkaUser can publish and the
audit-service KafkaUser can read. The consumer deduplicates delivery by event ID.

`PARTY_FULL_RECORD_EXPORTED` on the same topic records a staff read of a complete party record. It
adds the case reference, the approval ID and the username of the second person who approved it.

## Retention

- **10 years**, enforced two ways: a per-row `retention_until = occurred_at + INTERVAL '10 years'` set by the `trg_audit_retention` trigger, and the service property `openbank.gdpr.audit-retention-days: 3650`.
- Deletion before `retention_until` is not just policy — the DB-level delete rule blocks it entirely. Purge after expiry is an operational concern (a separate, audited maintenance job), not an ad-hoc `DELETE`.


## Bank-own transfer rail status (ADR-0344 phase 1b)

audit-service also reads `openbank.swift.institution-transfers`, swift-service's status of each bank-own transfer. It is money-path: each status is a transfer the rail executed. Rows are attributed to `swift-service` through the shared `TopicProducers` table, and the audit KafkaUser holds Read on the topic (`kafka-audit-mtls.yaml`).

audit-service also subscribes to `openbank.accounts.account.status-changed` and `openbank.accounts.savings-withdrawal.approved` (#9073), both attributed to `account-service` through `TopicProducers`. The subscriptions land before account-service moves those events off `openbank.accounts.account.created`, so no event is missed during the switch; the audit KafkaUser holds Read on both topics.

audit-service also subscribes to `openbank.transactions.dispute-refund.outcome` (#15759): whether the refund of an unauthorised payment was booked, refused or handed to staff. Rows are attributed to `transaction-service` through `TopicProducers`, and the audit KafkaUser holds Read on the topic.

audit-service also subscribes to `openbank.delegation.payment-proposal-events` (ADR-0383 D6, #16590), the lifecycle of payment proposals a customer's MCP client submits through delegation-service. Rows are attributed to `delegation-service` through `TopicProducers`, and the audit KafkaUser holds Read on the topic. The subscription lands before the producer publishes, so the consumer is inert until then; `rules.yaml` records that consumer-first exemption and the producer PR removes it.

audit-service also subscribes to `openbank.delegation.mcp-client-events` (ADR-0384 D2, #16605): MCP_CLIENT connection lifecycle facts and the per-client kill switch. Rows are attributed to `delegation-service` through `TopicProducers`, and the audit KafkaUser holds Read on the topic. The bank's operator who acted is recorded by delegation-service's own audit event; this topic carries the fact.

The central audit indexes new MCP records received on `openbank.agent.audit.events` under `ingress:mcp`. The producer envelope identifies the emitting service. When investigating records from before the channel index was populated, also include `unscoped:mcp` and match the producer event ID.

## delegation-service audit chain

`delegation-audit-chain-in` stores delegation-service's hash-linked audit envelopes from
`openbank.delegation.audit-chain` (ADR-0323, ADR-0401 D5). There is one envelope per
payment-proposal state change. It uses the same strict path as `agent-audit-events-in`:

- A record is acknowledged only after append-only persistence.
- Transient failures retry through `openbank.retry.audit.delegation-audit-chain-in_retry_*`.
- Poison records go to `openbank.dlq.audit.delegation-audit-chain-in`.

Each envelope names its own producer in `sourceService`, so attribution does not depend on the
topic.
