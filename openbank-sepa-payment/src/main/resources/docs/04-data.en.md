# Data

## Schema

Dedicated PostgreSQL database `openbank_sepa_payments` (reactive PG client + Flyway). The service's declared owned schema is `sepa_schema` (`governance.yaml`); migrations create the tables and the Hibernate-Reactive sequences.

```mermaid
erDiagram
  SEPA_PAYMENTS ||--o{ SEPA_PAYMENT_OUTBOX : "emits (by aggregate_id)"

  SEPA_PAYMENTS {
    bigint id PK "BIGSERIAL"
    uuid payment_id UK
    varchar idempotency_key UK
    varchar payment_type "SCT|SCT_INST"
    varchar status "RECEIVED|HELD|VALIDATED|PROCESSING|COMPLETED|REJECTED|RETURNED|CANCELLED"
    uuid debtor_account_id
    varchar debtor_iban
    varchar debtor_name
    varchar creditor_iban
    varchar creditor_name
    varchar creditor_bic
    numeric amount "NUMERIC(20,6)"
    varchar currency "ISO 4217"
    varchar remittance_info
    varchar end_to_end_id
    varchar reject_reason
    text reject_detail
    timestamptz submitted_at
    timestamptz completed_at
    timestamptz created_at
    timestamptz updated_at
    varchar purpose_code "V2: ISO 20022"
    varchar charge_bearer "V2: DEBT|CRED|SHAR|SLEV (def SLEV)"
    varchar instructed_agent_bic "V2"
    varchar category_purpose "V2"
    text regulatory_reporting "V2"
    varchar actor_id "V2"
    varchar channel "V2: def API"
    varchar ip_address "V2"
    varchar sca_reference "V2: PSD2 RTS Art.97"
    uuid consent_id "V2: TPP consent"
    boolean aml_screened "V2"
    timestamptz aml_screened_at "V2"
    date value_date "V2"
    timestamptz scheme_dispatched_at "V17: set before the scheme call"
    varchar scheme_verdict "V17: ACCEPTED|REJECTED"
    varchar scheme_reason_code "V17"
    boolean scheme_dispatch_tracked "V17: null = may have been sent"
    varchar initiated_by_account "V20: login account that created the payment"
    varchar initiator_person_id "V20: person behind the account"
    timestamptz held_at "V21: start of a hold"
  }

  SEPA_PAYMENT_OUTBOX {
    bigint id PK "BIGSERIAL"
    uuid event_id UK
    uuid aggregate_id
    varchar event_type
    text payload
    varchar status "PENDING|SENT|FAILED"
    integer attempt_count
    timestamptz sent_at
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
```

## Migrations

Flyway, immutable historical scripts, forward-only (`migrate-at-start: true`):

| Script | What it does | Rollback |
|---|---|---|
| `V1__create_sepa_payments.sql` | Table `sepa_payments` + indexes on status, debtor_account_id, created_at | `DROP TABLE sepa_payments` |
| `V2__compliance_fields.sql` | PSD2 RTS + SEPA CT Rulebook columns (purpose_code, charge_bearer, sca_reference, consent_id, aml_screened…), `chk_sepa_charge_bearer`, partial indexes | `ALTER TABLE … DROP COLUMN …` |
| `V3__create_sepa_payment_outbox.sql` | Table `sepa_payment_outbox` (transactional outbox) + indexes | `DROP TABLE sepa_payment_outbox` |
| `V4__hibernate_sequences.sql` | `sepa_payments_seq`, `sepa_payment_outbox_seq` (INCREMENT BY 50) — required by Hibernate Reactive + Panache (schema generation `none`) | `DROP SEQUENCE sepa_payments_seq, sepa_payment_outbox_seq` |
| `V17__sepa_scheme_dispatch_marker.sql`, `V18__validate_sepa_scheme_dispatch_checks.sql`, `V19__index_sepa_scheme_dispatch.sql` | Scheme dispatch marker (#19423): `scheme_dispatched_at`, `scheme_verdict`, `scheme_reason_code`, `scheme_dispatch_tracked`, two CHECKs and a partial index | Keep the columns on an application rollback; resolve held payments first (see the header of V17) |
| `V20__sepa_payment_initiator.sql` | `initiated_by_account`, `initiator_person_id`: the account that created the payment and the person behind it, from the verified token (ADR-0374). Immutable by trigger. Null when no creator is stored; the payment API does not return them | Roll the application back; the columns and the trigger can stay |
| `V21__sepa_payment_held_at.sql` | `held_at`: when a payment was held before it was sent (ADR-0374). Nothing writes it yet | First make sure that no payment is `HELD`, then roll the application back; the column can stay |
| `V22__sepa_payment_held_index.sql` | Partial index over held payments. The build scans the whole table: reads continue, writes wait until it ends | `DROP INDEX idx_sepa_payments_held;` |

> V4 fixes a runtime defect: BIGSERIAL only creates `<table>_id_seq`, but Hibernate allocates ids from `<table>_seq`. Guarded by the CI gate `hibernate-sequence-guard`. Never rewrite a migration once applied (checksum mismatch → startup fail; use `QUARKUS_FLYWAY_REPAIR_AT_START` if a live DB is affected).

## Indexes

- `sepa_payments(payment_id)` / `(idempotency_key)` — UNIQUE (idempotent create)
- `sepa_payments(status)`, `(debtor_account_id)`, `(created_at DESC)` — list filters
- `sepa_payments(actor_id|consent_id|value_date) WHERE … IS NOT NULL` — partial (compliance lookups)
- `sepa_payments(aml_screened) WHERE aml_screened = FALSE` — partial (un-screened backlog)
- `sepa_payment_outbox(status, created_at ASC)` — dispatcher poll
- `sepa_payment_outbox(aggregate_id)` — per-payment event lookup

## Retention

Declared retention policy: **7 years** (`governance.yaml: retentionPolicy`).

| Table | Retention | Reason |
|---|---|---|
| `sepa_payments` | 7 years (AML / payment records) | regulatory; overrides GDPR erasure for transaction records |
| `sepa_payment_outbox` | short-lived operational window after `SENT` | troubleshooting / replay (see operations) |

## PII fields (GDPR)

| Field | Classification | Notes |
|---|---|---|
| `debtor_iban` / `creditor_iban` | PII (direct identifier) | mask in logs; SEPA instruction asset |
| `debtor_name` / `creditor_name` | PII (personal data) | screened against sanctions lists on create |
| `debtor_account_id` | pseudonymized id | FK to account-service, no DB FK |
| `ip_address` / `actor_id` | PII / actor metadata | PSD2 audit/regulatory fields |
| `consent_id`, `sca_reference` | references | PSD2 consent / SCA evidence pointers |

Data classification: **confidential** (`governance.yaml`). The GDPR right to erasure does **not** apply to settled payment records — payment/AML record-keeping overrides it (see [06 — Compliance](./06-compliance.md)).

## Lineage

`dataLineageRole: both` (`governance.yaml`). Owned schema: `sepa_schema`. Dependent schemas: `transactions_schema`, `aml_schema`. Downstream lineage: creates in `transaction-service` (api), screens via `aml-service` (api), emits events to `audit-service` (topic).

## Outbox retention (SENT rows)

`sepa_payment_outbox` is a delivery buffer, not a record. Rows that reached the broker (`status = 'SENT'`) are deleted once their `sent_at` is older than `openbank.outbox.retention.sent-days` (default **7**), by libs-runtime's shared `OutboxSentRetentionJob` (ADR-0329, ADR-0327 D8). The repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`.

- Runs nightly (`openbank.outbox.retention.cron`, default `0 17 3 * * ?`) on every replica; each delete is bounded (`batch-size` 5 000, at most `max-batches` 200 per run), so a long-unpurged table drains over several nights.
- PENDING, FAILED, DISPATCHING and DEAD rows are never touched — DEAD rows are the producer-side DLQ.
- Replaying an event older than the window comes from the Kafka topic or audit-service, not from this table.
- Signals: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total`, and workflow liveness `outbox-sent-retention`.
- Opt-out: `openbank.outbox.retention.enabled=false` (logs a WARN at boot). Don't lower `sent-days` below what any reader of SENT rows needs.
