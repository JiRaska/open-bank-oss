# Data

## Persistence overview

- **Primary datastore:** PostgreSQL 16, dedicated database `openbank_sca` (reactive PG client; Flyway runs over the JDBC URL).
- **Schema generation:** `none` — Flyway is the single source of truth (`migrate-at-start: true`).
- **Signed device decisions:** durable, in PostgreSQL table `sca_device_decisions` (V13). Redis has no copy.
- **Transient state:** Redis (Valkey) holds OTPs and idempotency keys. Neither is durable; each entry expires with its own TTL (OTP: the challenge TTL; idempotency key: `openbank.sca.idempotency-ttl-seconds`, default 300 s and never longer than the challenge TTL).

> Note: `governance.yaml` declares the logical schema name `sca_schema` (ADR-0071 curatorial metadata); the live migrations create tables in the default `public` schema of the `openbank_sca` database.

## Flyway migrations

| Version | File | Purpose |
|---|---|---|
| V1 | `V1__init_sca.sql` | `sca_challenges` table + indexes on `party_id`, `status`, `expires_at` |
| V2 | `V2__create_sca_outbox.sql` | `sca_outbox` table + indexes on `(status, created_at)` and `aggregate_id` |
| V3 | `V3__hibernate_sequences.sql` | `sca_outbox_seq` sequence (INCREMENT BY 50) — required by Panache id allocation under `generation:none`. Rollback: `DROP SEQUENCE sca_outbox_seq;` |
| V4 | `V4__enrolled_devices.sql` | `sca_enrolled_devices` table + index on `party_id` (ADR-0021). Rollback: `DROP TABLE IF EXISTS sca_enrolled_devices;` (credentials are re-enrollable from the device) |
| V13 | `V13__durable_device_decisions.sql` | `sca_device_decisions` table + index on `decided_at`; `challenge_id` is its primary key and a foreign key to `sca_challenges`. Rollback: keep the table and its evidence |
| V18 | `V18__device_revocation_binding.sql` | `sca_challenges.dynamic_device_id`, the device a `DEVICE_REVOCATION` challenge revokes. Additive; roll the binary back before dropping the column |
| V19 | `V19__operator_approval_persons.sql` | `sca_operator_approvals.maker_person_id` and `decided_by_person_id`, the persons behind the maker and the checker of an operator approval, with a check that they differ. Nullable, not backfilled. Rollback: an abort during the canary returns to the earlier image; after the full rollout, roll forward. Keep `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true`, the columns and the check |

**Never rewrite an applied migration** (CLAUDE.md / Flyway gotcha) — add a new versioned migration instead.

## Tables

### `sca_challenges`
| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | `gen_random_uuid()` |
| `party_id` | UUID | indexed; PII link (pseudonymous identifier) |
| `purpose`, `method`, `status` | VARCHAR(50) | enum-backed; `status` defaults `PENDING` |
| `expires_at`, `completed_at`, `failed_at` | TIMESTAMPTZ | lifecycle timestamps |
| `failure_reason` | TEXT | set only on terminal FAILED |
| `attempt_count`, `max_attempts` | INT | default 0 / 3 |
| `dynamic_amount` | VARCHAR(30) | dynamic linking (RTS Art. 5) |
| `dynamic_currency` | VARCHAR(3) | |
| `dynamic_creditor_iban` | VARCHAR(34) | **PII** — creditor IBAN |
| `dynamic_creditor_name` | VARCHAR(255) | **PII** — creditor name |
| `dynamic_reference` | VARCHAR(255) | payment reference |
| `dynamic_device_id` | UUID | device to revoke (`DEVICE_REVOCATION` only), V18; PII link (pseudonymous identifier) |
| `redirect_url` | TEXT | |
| `created_at` | TIMESTAMPTZ | `NOW()` |

### `sca_enrolled_devices`
| Column | Type | Notes |
|---|---|---|
| `id` | UUID PK | |
| `party_id` | UUID | indexed; PII link |
| `credential_id` | TEXT UNIQUE | stable per-credential id the device presents |
| `public_key_spki` | TEXT | Base64 X.509 SubjectPublicKeyInfo (public key only — the **private key never leaves the device hardware keystore**) |
| `algorithm` | VARCHAR(16) | ES256 / ED25519 |
| `created_at` | TIMESTAMPTZ | |

### `sca_outbox`
Standard outbox table: `id BIGSERIAL`, `event_id UUID UNIQUE`, `aggregate_id UUID` (= partyId), `event_type` (e.g. `DEVICE_ENROLLED`), `payload TEXT`, `status`, `attempt_count`, `sent_at`, `last_error`, `created_at`, `updated_at`. Drained by `ScaOutboxDispatcher` to Kafka topic `openbank.sca.events`.

## PII inventory

| Field | Location | Classification | Handling |
|---|---|---|---|
| `party_id` | challenges, devices, outbox aggregate | pseudonymous identifier | not a direct identifier; resolves via `party-service` |
| `dynamic_device_id` | challenges | pseudonymous identifier | not a direct identifier; the id of a device in `sca_enrolled_devices`, linked to the person through `party_id` |
| `dynamic_creditor_iban` / `dynamic_creditor_name` | challenges | PII (payment context) | retained for dynamic-linking evidence; never logged in clear |
| `public_key_spki` | devices | non-secret (public key) | safe to persist; the matching private key stays on-device |
| `maker_person_id` / `decided_by_person_id` | `sca_operator_approvals` | pseudonymous staff identifier | not logged, not in the API or the approval event; kept and deleted with the approval row |
| OTP | Redis only | secret, transient | 300 s TTL, invalidated on success, never persisted to Postgres |
| signed device decision: `signature_b64`, `signed_payload_b64`, `credential_id`, `deciding_party_id` | `sca_device_decisions` (Postgres); copied into the `SCA_DEVICE_DECIDED` outbox event without `deciding_party_id`, but with the challenge's `partyId` | PII (authentication evidence) | holds the signature and the exact bytes the device signed (Base64, not encrypted). For a payment these include the amount and the creditor IBAN; for a device revocation, the id of the device being removed |
| `SCA_DEVICE_DECIDED` event: both fields above, `credentialId`, `partyId` | Kafka topic `openbank.sca.events`; copied to audit-service; stored by analytics-sink without the signature and the signed bytes | PII (authentication evidence) | for a device revocation the event carries the id of the removed device, as the `DEVICE_REVOKED` event does (`aggregateId`). Retention is below |

Overall data classification (`governance.yaml`): **restricted**.

## Retention

| Data | Retention |
|---|---|
| `sca_device_decisions` | `openbank.sca.decision-retention-days` after `decided_at` (default **1826** days, 5 years), then deleted daily by `DecisionEvidencePurgeScheduler` (`openbank.sca.decision-purge.enabled`, default `true`) |
| `sca_operator_approvals` | `openbank.sca.approval-retention-days` after `expires_at` (default **1826** days, 5 years), then deleted daily by `OperatorApprovalPurgeScheduler`; includes the person ids of the maker and the checker |
| `sca_challenges`, `sca_enrolled_devices` | **5 years** intended (`governance.yaml: retentionPolicy`), consistent with PSD2/AMLD authentication-evidence keeping. **Not enforced yet:** no job deletes these rows (#19286) |
| `sca_outbox` | `SENT` rows are deleted after **7 days** by default; other rows are never deleted automatically (see below) |
| Published events | Kafka topic `openbank.sca.events`: **7 days**; stored by audit-service: **10 years**; stored by analytics-sink: **10 years** |
| OTPs, idempotency keys (Redis) | seconds–minutes (TTL, default 300 s) |

`evidenceExported: true` — authentication-evidence records are exported to the audit/evidence pipeline.

## Outbox retention (SENT rows)

`sca_outbox` is a delivery buffer, not a record. Rows that reached the broker (`status = 'SENT'`) are deleted once their `sent_at` is older than `openbank.outbox.retention.sent-days` (default **7**), by libs-runtime's shared `OutboxSentRetentionJob` (ADR-0329, ADR-0327 D8). The repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`.

- Runs nightly (`openbank.outbox.retention.cron`, default `0 17 3 * * ?`) on every replica; each delete is bounded (`batch-size` 5 000, at most `max-batches` 200 per run), so a long-unpurged table drains over several nights.
- PENDING, FAILED, DISPATCHING and DEAD rows are never touched — DEAD rows are the producer-side DLQ.
- Replaying an event older than the window comes from the Kafka topic or audit-service, not from this table.
- Signals: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total`, and workflow liveness `outbox-sent-retention`.
- Opt-out: `openbank.outbox.retention.enabled=false` (logs a WARN at boot). Don't lower `sent-days` below what any reader of SENT rows needs.
