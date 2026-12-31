# Data

## Schema

The service owns a dedicated PostgreSQL database `openbank_interest`. Migrations create the tables in the default schema (no explicit schema prefix in the DDL).

> Note on naming: the per-service governance manifest (`governance.yaml`) declares the owned schema as `interest_schema` and a dependent schema `accounts_schema` for lineage purposes; the actual Flyway DDL uses the default schema of the `openbank_interest` database. Treat `governance.yaml` as the lineage/catalog declaration and the migrations below as the physical truth.

```mermaid
erDiagram
  INTEREST_RATE_CONFIGS ||--o{ INTEREST_ACCRUALS : "config_id"
  INTEREST_CAPITALIZATIONS ||--o| WITHHOLDING_TAX : "capitalization_id"
  WITHHOLDING_REMITTANCE ||--o{ WITHHOLDING_TAX : "remittance_id (after REMITTED)"

  INTEREST_RATE_CONFIGS {
    uuid id PK
    varchar product_id
    enum rate_type "FIXED|VARIABLE|TIERED"
    numeric annual_rate "10,6"
    numeric min_balance "20,4"
    numeric max_balance "20,4 nullable"
    enum day_count "ACT_365|ACT_360|ACT_ACT|30_360"
    date effective_from
    date effective_to
    boolean active
  }

  INTEREST_ACCRUALS {
    uuid id PK
    uuid account_id
    varchar product_id
    uuid config_id FK
    date accrual_date
    numeric balance "20,4"
    numeric daily_rate "14,10"
    numeric accrued_amount "20,6"
    char currency "3"
    enum status "ACCRUING|CAPITALIZED|REVERSED|SUSPENDED"
    timestamptz capitalized_at
  }

  INTEREST_CAPITALIZATIONS {
    uuid id PK
    uuid account_id
    varchar product_id
    date period_from
    date period_to
    numeric total_accrued "20,6"
    numeric capitalized_amount "20,4"
    numeric gross_amount "20,4"
    numeric tax_amount "20,4"
    numeric net_amount "20,4"
    char currency "3"
    uuid ledger_entry_id "nullable"
  }

  WITHHOLDING_TAX {
    uuid id PK
    uuid capitalization_id FK
    uuid account_id
    varchar party_ref "nullable — fast-follow"
    date period_from
    date period_to
    numeric taxable_base "20,4"
    numeric rate "6,4"
    numeric tax_amount "20,4"
    char currency "3 (CZK)"
    enum treatment "WITHHELD|NOT_WITHHELD|EXEMPT|DEFERRED_FX"
    varchar exempt_code
    enum status "RECORDED|REMITTED|RECONCILED|REVERSED"
    uuid remittance_id FK "nullable until REMITTED"
  }

  WITHHOLDING_REMITTANCE {
    uuid id PK
    int period_year
    int period_month
    varchar authority "CZ-FU"
    char currency "3 (CZK)"
    numeric total_tax_amount "20,4"
    int item_count
    date due_date
    enum status "PENDING|SETTLED"
  }

  INTEREST_OUTBOX {
    bigserial id PK
    uuid event_id UK
    uuid aggregate_id
    varchar event_type
    text payload
    varchar status
    int attempt_count
    timestamptz sent_at
    text last_error
  }
```

## Migrations

Flyway, immutable historical scripts, forward-only (`migrate-at-start: true`):

| Script | What it does | Rollback note |
|---|---|---|
| `V1__init_interest.sql` | Enums (`interest_rate_type`, `accrual_status`, `day_count`), tables `interest_rate_configs`, `interest_accruals` (unique `(account_id, accrual_date, product_id)`), `interest_capitalizations`, indexes | drop tables + enums |
| `V2__create_interest_outbox.sql` | Table `interest_outbox` + status/aggregate indexes (transactional outbox) | drop table |
| `V3__withholding_tax.sql` | ADR-0033: enums `withholding_treatment` / `withholding_tax_status`; adds `gross/tax/net_amount` to capitalizations (backfill net = gross = prior amount, tax = 0); table `withholding_tax` | rollback note embedded in the script (drop table, drop columns, drop types) |
| `V4__withholding_remittance.sql` | ADR-0038: enum `withholding_remittance_status`; table `withholding_remittance` (unique `(period_year, period_month, authority)`); adds `withholding_tax.remittance_id` FK | reversible — drop column / table / type; statuses can be reset `REMITTED → RECORDED` |
| `V5__hibernate_sequences.sql` | Creates `interest_outbox_seq INCREMENT BY 50` (Hibernate Reactive PanacheEntity id allocation; `generation: none`) | `DROP SEQUENCE interest_outbox_seq` |

## Indexes

- `interest_accruals(account_id)`, `(accrual_date)`, `(status)` — account/period/status queries.
- `interest_capitalizations(account_id)` — capitalization history.
- `interest_rate_configs(product_id)` — active-rate lookup.
- `withholding_tax(account_id)`, `(capitalization_id)`, `(status)`, `(remittance_id)` — remittance assembly and lineage.
- `interest_outbox(status, created_at ASC)`, `(aggregate_id)` — dispatcher poll + ordering.

## Retention

Declared service retention policy: **5 years** (`governance.yaml: retentionPolicy`).

| Table | Retention | Reason |
|---|---|---|
| `interest_rate_configs` | retained (logical deactivation via `active=false`) | audit, reproducibility of past accruals |
| `interest_accruals` | retained per policy | reconstruction of credited interest |
| `interest_capitalizations` | retained per policy | tax base evidence; ties to ledger credit |
| `withholding_tax` | retained per policy | **tax evidence** — withheld-at-source liability record |
| `withholding_remittance` | retained per policy | tax evidence — monthly *Vyúčtování daně vybírané srážkou* |
| `interest_outbox` | short-lived after SENT | troubleshooting / replay |

> Tax-evidence retention is bounded by Czech tax-administration time limits (daňový řád); the 5-year service policy is the declared baseline. Confirm against the firm's tax-records retention schedule before go-live (TBD — not encoded in the service).

## PII / sensitive fields

`interest-service` stores **no direct natural-person identifiers** (no name, no birth number, no IBAN). The closest links are pseudonymous:

| Field | Classification | Notes |
|---|---|---|
| `account_id` | pseudonymous reference | FK-by-value to account-service; no DB FK |
| `withholding_tax.party_ref` | pseudonymous reference (tax subject) | nullable in v1 until account→party tax resolution lands |
| amounts / rates | financial data (confidential) | not personal identifiers, but commercially sensitive |

Data classification: `internal` (`governance.yaml: dataClassification`). The withholding records are tax data about an identifiable beneficiary once `party_ref` is populated, so they fall under GDPR processing for the tax legal obligation — see [06 — Compliance](./06-compliance.md).

## Lineage

- **Upstream (declared):** `accounts_schema` (account → party context; the `balance` used in accrual is supplied in the request, not read from a DB FK).
- **Downstream (declared):** `account-service` (relation `api`, "accrues").
- **Event lineage:** outbox → Kafka → tax/reporting consumer, ledger-service, audit-service.

## Outbox retention (SENT rows)

`interest_outbox` is a delivery buffer, not a record. Rows that reached the broker (`status = 'SENT'`) are deleted once their `sent_at` is older than `openbank.outbox.retention.sent-days` (default **7**), by libs-runtime's shared `OutboxSentRetentionJob` (ADR-0329, ADR-0327 D8). The repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`.

- Runs nightly (`openbank.outbox.retention.cron`, default `0 17 3 * * ?`) on every replica; each delete is bounded (`batch-size` 5 000, at most `max-batches` 200 per run), so a long-unpurged table drains over several nights.
- PENDING, FAILED, DISPATCHING and DEAD rows are never touched — DEAD rows are the producer-side DLQ.
- Replaying an event older than the window comes from the Kafka topic or audit-service, not from this table.
- Signals: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total`, and workflow liveness `outbox-sent-retention`.
- Opt-out: `openbank.outbox.retention.enabled=false` (logs a WARN at boot). Don't lower `sent-days` below what any reader of SENT rows needs.

## Capitalization ledger receipt

A nonzero capitalization records the actual confirmed ledger journal UUID in the existing `ledgerEntryId` field, in the same local transaction as the capitalization, withholding record, outbox event and accrual transition. The REST adapter accepts a receipt only when its status is `POSTED` and its transaction identity matches the deterministic capitalization request. It reuses the existing business idempotency key; obtaining the receipt does not post a second journal. A zero-amount capitalization has no journal and keeps a null reference. Adapters without a receipt also leave it explicitly unknown.

This link proves a confirmed posting response, not complete account history or an authenticated economic classification of arbitrary ledger origins. Historical null references are not backfilled from descriptions or guessed IDs. Existing source retention and erasure rules apply; the reference creates no new retention period.

## Product-IR shadow (ADR-0352 phase 3)

Migration V21 adds two tables. Nothing on the posting path reads or writes either of them. `interest_product_shadow_input` is the shadow queue. It has one row per committed `interest_accruals` or `interest_capitalizations` row (`source_kind`, `source_id`, unique together). The comparator enqueues rows only after the legacy transaction has committed, so `InterestService` itself writes nothing new. A row ends `DONE` with an outcome: `AGREED`, `DIVERGED`, `RULE_UNMAPPED`, `NO_PIN`, `NO_IR`, `VERIFICATION_DISABLED`, `VERIFICATION_FAILED`, `IR_EVALUATION_FAILED`, `SOURCE_MISSING`, `CLAIM_EXHAUSTED`, or a retry reason ending `_EXHAUSTED`. When a comparison was made, the row also keeps the IR `rule_id` and both amounts (`legacy_amount`, `ir_amount`, scale 6), so a divergence can be read without re-running it. `interest_product_revision_ir` is the service's immutable local copy of a pinned revision's product IR and its publish-path signature. It is written once per revision and a trigger protects it; a revision without IR is recorded as well. Rollback drops both tables and the trigger function. The previous release neither writes nor reads them.
