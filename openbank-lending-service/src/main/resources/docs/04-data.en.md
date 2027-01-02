# Data

## Datastore

- **Engine:** PostgreSQL 16, reactive Postgres client + Hibernate Reactive (Panache).
- **Database:** `openbank_lending` (reactive URL `postgresql://…/openbank_lending`). Governance schema name: `lending_schema` (`governance.yaml`).
- **Schema generation:** `none` — schema is owned by Flyway (`migrate-at-start: true`, `validate-on-migrate: false`).
- **Data classification:** confidential. Data lineage role: both (producer + consumer).

## Tables

| Table | Purpose | Key columns |
|---|---|---|
| `loan_application` | Origination — application in the four-eyes flow | `id`, `party_id`, `requested_amount`+`currency`, `nominal_annual_rate`, `term_periods`, `method`, `status`, `proposed_by` (maker), `decided_by` (checker), `decision_reason`, `created_at`, `decided_at` |
| `loan` | Servicing — live loan booked from a disbursed application | `id`, `application_id` → `loan_application`, `party_id`, `principal`+`currency`, `nominal_annual_rate`, `term_periods`, `method`, `status`, `disbursed_at`, `version` (optimistic lock) |
| `installment` | Contractual repayment schedule, one row per installment | `id`, `loan_id` → `loan`, `number`, `due_date`, `currency`, `opening_balance`, `principal`, `interest`, `payment`, `closing_balance`, `paid`+`paid_at`, `interest_accrued`+`accrued_at`, `settled_principal`+`settled_interest` (V43; `paid` holds exactly when both equal the scheduled amounts); `UNIQUE(loan_id, number)` |
| `loan_repayment` | One repayment: the intent committed before any money moves, then its receipt (V43). Append-only by trigger | `id`, `loan_id` → `loan`, `source` (`AMOUNT`/`INSTALLMENT`), `idempotency_key`, `amount`, `currency`, `allocation_order`, `debit_reference`, `debit_account_id`, `debit_attempts`, `debit_confirmed_at`, `next_recovery_at`, `synthetic`, `business_date`, `status` (`PENDING`/`COMPLETED`/`REFUSED`); `UNIQUE(loan_id, source, idempotency_key)`; at most one `PENDING` per loan |
| `loan_repayment_allocation` | The split of a repayment, one row per ledger posting (V43). Append-only by trigger | `repayment_id` → `loan_repayment`, `line_number`, `installment_id`, `installment_number`, `component`, `amount`, `posting_reference` |
| `lending_product_shadow_input` | One repayment decision for the product-IR shadow (ADR-0352, V44). Never read by a repayment | `id`, `loan_id`, `repayment_id` → `loan_repayment` (null for a refusal), `source`, the loan's IR pin, `business_date`, `currency`, `amount`, `due_*` (before the repayment) and `paid_*` per component, `legacy_refused`, `status` (`PENDING`/`CLAIMED`/`DONE`), `attempts`, `claim_token` (a claim writes only while the row carries its token), `outcome`, `rule_id`, `diverged_components` |
| `lending_product_revision_ir` | Immutable copy of a catalog revision's signed product IR, written only after its signature verified (V44) | `revision_id` PK, `product_code`, `revision_number`, `ir_version`, `revision_hash`, `ir_json`, `key_id`, `algorithm`, `signature`, `ml_dsa_key_id`+`ml_dsa_signature` |
| `loan_ledger_void` | Marks a loan whose backfilled ledger legs are being offset, so that no other posting starts (V43) | `loan_id` PK → `loan`, `void_request_id`, `started_at` |
| `loan_exit` | The one settlement or withdrawal of a loan: its amounts, committed before the first posting, then its completion (V45). Append-only by trigger; while it is open, triggers also refuse repayments and changes of the loan and its installments | `loan_id` PK → `loan`, `kind` (`SETTLEMENT`/`WITHDRAWAL`), `settlement_quote_id`, `currency`, `principal_amount`+`principal_reference`, `charge_amount`+`charge_reference`, `business_date`, `requested_by`, `requested_at`, `synthetic`, `next_recovery_at`, `completed_at` |
| `collateral` | Security registered against a loan (AnaCredit categories) | `id`, `loan_id` → `loan`, `type`, `description`, `market_value`+`currency`, `haircut` (`[0,1]`), `valued_at` |
| `lending_outbox` | Transactional outbox (ADR-0003) | `id` (BIGSERIAL), `event_id` (unique), `aggregate_id`, `event_type`, `payload`, `status`, `attempt_count`, `sent_at`, `last_error`, `created_at`, `updated_at` |
| `loan_provisioning` | IFRS 9 stage/ECL history, one row per loan per reporting period (ADR-0028 Phase 3) | `id`, `loan_id` → `loan`, `period` (`yyyy-MM`), `as_of`, `outstanding_balance`+`currency`, `days_past_due`, `bucket`, `stage`, `expected_credit_loss`, `created_at`; `UNIQUE(loan_id, period)` |
| `loan_allowance_release` | The loss allowance released when a loan left the book, one row per loan (V46). Written by a trigger when the release posting enters the outbox, so both commit together; why the loan left is its terminal status | `provisioning_id` PK → `loan_provisioning`, `loan_id` UNIQUE → `loan`, `amount`+`currency`, `released_on` (accounting date), `recorded_at` |
| `loan_decline_review` | Customer-requested human review of an engine decline; at most one per application (V32) | `id`, `application_id` (unique) → `loan_application`, `party_id`, `requested_at`, `engine_outcome`/`engine_reasons`/`policy_versions`/`engine_decided_at` (snapshot), `status` (`REQUESTED`/`CONFIRMED`/`OVERTURNED`), `reviewed_by`, `reviewed_at`, `review_reason` (mandatory once decided), `successor_application_id` (set only when overturned). `loan_application.predecessor_application_id` links a successor back |

### PostgreSQL enum types (V1)

`amortization_method` (`ANNUITY`, `EQUAL_PRINCIPAL`, `BULLET`); `application_status` (`PROPOSED`, `APPROVED`, `REJECTED`, `DISBURSED`); `loan_status` (`ACTIVE`, `CLOSED`, `WRITTEN_OFF`); `collateral_type` (`REAL_ESTATE`, `VEHICLE`, `SECURITIES`, `CASH_DEPOSIT`, `GUARANTEE`, `OTHER`).

`loan_provisioning.bucket` / `.stage` are plain `VARCHAR`, not Postgres enums (`DelinquencyBucket` / `Ifrs9Stage` names from `openbank-libs-domain`) — kept consistent with how the same libs enums are already stored elsewhere, and avoids an enum-type migration if libs adds a stage later.

### Money representation

Monetary amounts are `NUMERIC(20,2)` with a separate `CHAR(3)` ISO-4217 `currency`; rates are `NUMERIC(10,6)`, haircut `NUMERIC(5,4)`. Loans are single-currency.

### Indexes

`idx_loan_application_party`, `idx_loan_application_status`, `idx_loan_party`, `idx_loan_status`, `idx_installment_loan`, partial `idx_installment_due (due_date) WHERE paid = FALSE`, partial `idx_installment_accruable (due_date) WHERE paid = FALSE AND interest_accrued = FALSE` (drives the accrual pass), `idx_collateral_loan`, `idx_lending_outbox_status (status, created_at)`, `idx_lending_outbox_aggregate`, `idx_loan_provisioning_loan_period (loan_id, period DESC)` (drives the delta-baseline read and the idempotency check).

## Flyway migrations

| Version | File | What it does |
|---|---|---|
| **V1** | `V1__init_lending.sql` | Enum types; `loan_application`, `loan`, `installment`, `collateral`, `lending_outbox`; all indexes |
| **V2** | `V2__installment_interest_accrual.sql` | Adds `installment.interest_accrued` + `accrued_at`; partial `idx_installment_accruable` (servicing posting loop, ADR-0028 Phase 2) |
| **V3** | `V3__hibernate_sequences.sql` | `CREATE SEQUENCE lending_outbox_seq INCREMENT BY 50` — Panache id allocation needs `<table>_seq`; CREATE TABLE only made `<table>_id_seq`, and generation is `none`. Rollback: `DROP SEQUENCE lending_outbox_seq;` |
| **V4** | `V4__loan_provisioning.sql` | Adds `loan_provisioning` (IFRS 9 stage/ECL history) + `idx_loan_provisioning_loan_period` (ADR-0028 Phase 3). Rollback: `DROP TABLE loan_provisioning;` |
| **V29** | `V29__lending_outbox_id_sequence_alignment.sql` | Points `lending_outbox.id`'s default at `lending_outbox_seq` — native inserts (`loan.interest_accrued`) drew ids from the BIGSERIAL sequence starting at 1 and collided with the Panache entity path's pooled ids (23505). Rollback: `ALTER TABLE lending_outbox ALTER COLUMN id SET DEFAULT nextval('lending_outbox_id_seq');` |
| **V32** | `V32__loan_decline_review.sql` | Adds `loan_decline_review` (CHECK constraints: decided ⇒ reviewer + reason ≥ 10 chars; successor ⇔ `OVERTURNED`). Rollback: `DROP TABLE loan_decline_review;` — only before the first review is written |
| **V34** | `V34__loan_application_predecessor.sql` | Adds `loan_application.predecessor_application_id` (back link from a decline-review successor). Rollback: `ALTER TABLE loan_application DROP COLUMN predecessor_application_id;` |
| **V43** | `V43__loan_repayment_allocation.sql` | Repayment allocation (ADR-0264 phase D): `settled_principal`/`settled_interest` on `installment`, backfilled for paid rows; `allocation_order` on `loan` and `catalog_allocation_order` on `loan_application`; `loan_repayment`, `loan_repayment_allocation` and `loan_ledger_void`; `first_requested_date` on `lending_accrual_progress`; `unapplied_credit_interest` on `settlement_quote`. Rollout and rollback notes are in the file: do not use the new endpoint while the previous version still runs; on rollback keep the schema and finish `PENDING` repayments first |
| **V44** | `V44__product_ir_shadow.sql` | Product-IR shadow (ADR-0352 phase 3): the signed IR identity on `loan_application` (`catalog_ir_*`) and `loan` (`product_ir_*`); `lending_product_shadow_input` and `lending_product_revision_ir`. The state column is `SIGNED`, `NONE` (published without IR), `INCOMPLETE` (it had an IR without a complete signed identity) or null = unknown, which every earlier loan keeps. Rollback note in the file: the previous version ignores all of it |
| **V45** | `V45__loan_exit_intent.sql` | Settlement and withdrawal intent (#20399): `loan_exit` and the triggers that freeze a loan while its row is open. Rollout and rollback notes are in the file: do not settle or withdraw while the previous version still runs, check earlier failed attempts against the ledger, and on rollback finish open rows first and keep the schema. In addition, do not write off or reschedule either, and wait until the new version is fully promoted. |
| **V46** | `V46__loan_allowance_release.sql` | Released allowances (#9889): `loan_allowance_release`, its outbox trigger, a backfill from the release events still in the outbox, and `idx_loan_provisioning_loan_as_of`. Releases whose event was purged are not recovered; the movement report counts those loans. Rollback notes are in the file |
| **V47** | `V47__loan_withdrawal_cash_collection.sql` | Withdrawal cash collection: `loan_disbursement_receipt` (filled from `loan.disbursed`) and the debit account and reference nonce on `loan_exit`. Do not withdraw while the previous version still runs: it unwinds without a debit. |

**Rule (CLAUDE.md):** never edit a migration after it is applied to a live DB — add a new versioned migration. `validate-on-migrate` is off; use `QUARKUS_FLYWAY_REPAIR_AT_START` only as a transient recovery measure.

## PII & sensitive fields

| Field | Classification | Notes |
|---|---|---|
| `party_id` (all tables) | Pseudonymous identifier | UUID reference to `party-service`; no name/contact data stored here |
| `requested_amount` / `principal` / `interest` / `market_value` | Confidential financial | Loan economics |
| `proposed_by` / `decided_by` | Operator identity | JWT subject of the acting bank officer (maker/checker) — internal staff identifier |
| `decision_reason` | Confidential | Free text; may carry credit-decision rationale |
| `lending_outbox.payload` | Confidential | Event JSON containing `loanId`, `partyId`, amounts |
| `loan_provisioning.*` | Confidential financial | IFRS 9 stage/ECL history feeds AnaCredit/FINREP; no direct PII, but the aggregate loan-level impairment is examiner-sensitive |
| `lending_product_shadow_input` amounts | Confidential financial | What was due and paid at one repayment. Erased as soon as the comparison agrees or can never be made, otherwise after `fact-retention` (default 30 days) |

No customer name, address, IBAN or national ID is stored in this service — only the pseudonymous `party_id`.

## Retention

- **Policy:** 7 years (`governance.yaml: retentionPolicy`), consistent with credit-agreement / accounting record-keeping obligations. AML-driven holds may extend this for flagged cases.
- Closed (`CLOSED`) and written-off (`WRITTEN_OFF`) loans are retained for the statutory period rather than erased; GDPR erasure is overridden by legal record-keeping obligations (see [06 — Compliance](./06-compliance.md)).
- `lending_product_shadow_input` is evidence about the product IR, not a credit record: a finished row is deleted 180 days after its outcome (`openbank.lending.product-shadow.evidence-retention`, never less than 90), in bounded batches. An unfinished row is never deleted; its amounts are still erased after `fact-retention`. The repayment itself stays in `loan_repayment`.
- `evidenceExported: false` — this service is not yet wired into the central evidence-export pipeline.
