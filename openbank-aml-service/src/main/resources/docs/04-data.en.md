# Data

## Schema

The service owns a **dedicated PostgreSQL database** `openbank_aml` (reactive PG client + JDBC for Flyway). Tables are created in the default `public` schema by the migrations; the **declared logical schema name** in `governance.yaml` is `aml_schema` (data domain `compliance`, classification `restricted`). `quarkus.hibernate-orm.database.generation=none` — Flyway is the sole schema authority.

```mermaid
erDiagram
  AML_CASES ||--o{ AML_OUTBOX : "emits (by aggregate_id)"

  AML_CASES {
    bigint id PK "Panache, seq aml_cases_seq"
    uuid case_id UK "external case id"
    varchar idempotency_key UK "create dedup"
    uuid party_id "FK to party-svc, no DB FK"
    uuid account_id "nullable"
    uuid transaction_id "nullable"
    varchar customer_reference
    varchar screening_type "CUSTOMER_ONBOARDING|TRANSACTION_MONITORING|PERIODIC_REVIEW|MANUAL_INVESTIGATION"
    varchar risk_level "LOW|MEDIUM|HIGH|CRITICAL"
    varchar status "OPEN|UNDER_REVIEW|ESCALATED|CLEARED|BLOCKED"
    varchar alert_code
    text alert_detail
    varchar matched_entity
    text decision_reason
    varchar assigned_analyst
    varchar decided_by
    timestamptz screened_at
    timestamptz decided_at
    timestamptz created_at
    timestamptz updated_at
    varchar matched_list "V2 — 5AMLD list"
    numeric match_score "V2 — 0..100"
    boolean false_positive "V2"
    boolean sar_filed "V2 — 6AMLD"
    varchar sar_reference "V2"
    boolean escalated_to_mlro "V2 — MLRO"
    numeric amount "V2, nullable"
    char currency "V2, ISO 4217"
  }

  AML_OUTBOX {
    bigint id PK "Panache, seq aml_outbox_seq"
    uuid event_id UK
    uuid aggregate_id "= case id (partition key)"
    varchar event_type
    text payload "JSON"
    varchar status "PENDING|SENT|FAILED|DEAD"
    integer attempt_count
    timestamptz sent_at
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
```

## Migrations

Flyway, immutable historical scripts, forward-only (`migrate-at-start=true`):

| Script | What it does | Rollback note |
|---|---|---|
| `V1__create_aml_cases.sql` | Table `aml_cases` + indexes on party_id, status, screening_type, created_at | `DROP TABLE aml_cases;` |
| `V2__compliance_fields.sql` | FATF/5AMLD/6AMLD compliance columns: matched_list, match_score, false_positive(+reason/by/at), sar_filed(+reference/at), reviewed_by/at, escalated_to_mlro(+at), transaction_id, amount, currency, notes; partial indexes for SAR / false-positive / MLRO / transaction | drop added columns + their partial indexes |
| `V3__create_aml_outbox.sql` | Table `aml_outbox` (transactional outbox, ADR-0050) + indexes on (status, created_at) and aggregate_id | `DROP TABLE aml_outbox;` |
| `V4__hibernate_sequences.sql` | Sequences `aml_cases_seq`, `aml_outbox_seq` (INCREMENT BY 50) — Panache id allocation under `generation:none` | `DROP SEQUENCE aml_cases_seq, aml_outbox_seq;` |
| `V5__amount_check_constraints.sql` | CHECK `amount IS NULL OR amount > 0`; CHECK `match_score` in 0..100 | drop the two constraints |

> The `V4` sequence migration fixes the known Hibernate-Reactive + Panache id-allocation defect (BIGSERIAL only creates `<table>_id_seq`, but Panache expects `<table>_seq`). The CI gate `hibernate-sequence-guard` guards against regressions.

## Indexes

- `aml_cases(case_id)` UNIQUE, `aml_cases(idempotency_key)` UNIQUE — external id + create dedup
- `aml_cases(party_id)`, `aml_cases(status)`, `aml_cases(screening_type)`, `aml_cases(created_at DESC)` — list/filter queries
- `aml_cases(sar_filed, created_at DESC) WHERE sar_filed` — 6AMLD SAR reporting
- `aml_cases(false_positive) WHERE NOT false_positive`, `aml_cases(escalated_to_mlro) WHERE escalated_to_mlro`, `aml_cases(transaction_id) WHERE transaction_id IS NOT NULL`
- `aml_outbox(status, created_at ASC)` — dispatcher poll; `aml_outbox(aggregate_id)`

## Count-pack SHADOW epoch evidence

`V14__aml_count_shadow_epoch.sql` records immutable, signed count-pack epochs for the AML
domain. The epoch key serializes concurrent inserts of the same epoch. Each successor
references its immutable predecessor and advances the effective time. Retrying an identical
envelope replays the existing row. Rollback creates a new verified epoch referring to the
earlier artifact. Stop the shadow publisher and retain these rows when reverting the code.

The stored envelope may also carry an optional ML-DSA-87 signature half over the same signing
input as the Ed25519 signature (ADR-0403 D3 step 1). It is kept inside `envelope_json`, so no
schema change is needed. An envelope without the half keeps its original digest unchanged.
When the half is present the reader verifies it with the trusted ML-DSA-87 key and fails
closed: a dual envelope with no trusted key, or with an invalid half, is rejected rather than
pinned. No publisher signs the second half yet.

## Retention

| Table | Retention | Reason |
|---|---|---|
| `aml_cases` | 10 years (declared `retentionPolicy`) | AMLD 6 Art. 40 record-keeping; overrides GDPR erasure |
| `aml_outbox` | until SENT + short window | troubleshooting / replay; not a long-term store |

`evidenceExported: true` in `governance.yaml` — case lifecycle events are exported as audit evidence via Kafka → `audit-service`.

## PII fields (GDPR)

| Field | Classification | Note |
|---|---|---|
| `party_id` | pseudonymized id | references party-service; no name stored here |
| `customer_reference` | pseudonymized business reference | not a direct identifier on its own |
| `matched_entity` / `matched_entity_name` / `matched_list` | special-category-adjacent (AML match) | restricted; visible to compliance roles only |
| `assigned_analyst` / `decided_by` / `false_positive_by` / `reviewed_by` | staff identifiers | operator accountability, audit |
| `account_id` / `transaction_id` | pseudonymized ids | nullable references to other services |

The case record is **restricted** (`dataClassification: restricted`). GDPR **right to erasure** does NOT apply — AMLD record-keeping overrides it for the 10-year period (see [06 — Compliance](./06-compliance.md)).

## Data lineage (governance.yaml)

- **Upstream (api):** sepa-payment, sepa-instant, domestic-payment, swift-service — payment surfaces that submit screening cases.
- **Upstream (topic):** kyc-service (triggers), sanctions-service (updates).
- **Owned schema:** `aml_schema`. **Dependent schemas:** sepa_schema, domestic_schema, swift_schema, sepa_instant_schema.
- `dataLineageRole: both` — the service is both a consumer and a producer of compliance data.

## Transaction-monitoring intake (ADR-0371, migration V11)

Post-booking monitoring records booked money movement and counts it per party. None of it is on a payment path.

| Table | Key | Purpose |
|---|---|---|
| `aml_booked_movement` | `(journal_entry_id, account_id, currency)` | one booked change of one customer account in one currency, from the ledger's `AccountBookedChanged`; the key is the booking's business key, so a redelivered or re-emitted event is a no-op |
| `aml_movement_origin` | `transaction_id` | rail of the originating transaction, from `TransactionInitiated`; first write wins |
| `aml_account_party` | `account_id` | account → owning party, remembered after the account authority answered |
| `aml_movement_counter` | `(party_id, currency, direction, rail, scheme_revision, bucket_start, band_code)` | rolling counts |

- Counters never sum or convert amounts and never span currencies; `currency` is part of the key and an amount band belongs to one currency.
- Bucket width and amount bands are **data** (`openbank.aml.monitoring.counter-scheme.resource`). The file in this repository is synthetic; its bands mean nothing. `scheme_revision` is part of the counter key, so a changed band starts new counters.
- Every movement counts under band `ALL` plus each band that contains its amount.
- A movement is attributed (party, rail) and counted in one transaction by the `aml-movement-attribution` sweep. A booking with no originating transaction event is counted under rail `NONE` after `origin-grace`. A movement whose account has no known party stays uncounted and is retried.
- Known limits: a reversal is booked by the ledger as an opposite movement and counts as one; counterparty attributes are on no event today.
- These tables hold party and account identifiers and amounts. They are monitoring records under the same retention duty as cases; the period is not asserted here (ADR-0371).

## Transaction-monitoring evaluation (ADR-0371, migration V12)

| Table | Key | Purpose |
|---|---|---|
| `aml_monitoring_evaluation` | `(party_id, pack_hash)` | latest evaluation of a party under one pack content: `NO_FINDING`, `FINDING` or `INCOMPLETE` with the reason |
| `aml_monitoring_hit` | `hit_id`; unique `(party_id, scenario_code, window_start)` | one row per party, scenario and window with the pack hash and the counter snapshot; a repeat detection refreshes it |

- There is no "clear" outcome. `NO_FINDING` means the pack's rules did not match the counts; `INCOMPLETE` means the pack could not be evaluated. Neither is a statement about the party.
- The pack, its two vocabularies and its count features are **data** (`openbank.aml.monitoring.pack.*`). The shipped files are synthetic. A feature is pinned by a hash over its currency, band, direction, rail and window, so editing a window invalidates the pack's pin and the service does not start.
- SHADOW is the default: a hit is recorded and nothing else happens. With `openbank.aml.monitoring.evaluation.open-cases=true` a hit opens an `AmlCase` of type `TRANSACTION_MONITORING` keyed by party, scenario and window.
- Shipped scenarios: repeated movements in a below-mark band (three currency/direction variants). Rapid pass-through and activity after long inactivity are **not** shipped: a pack rule compares one count with a minimum, and those two need a conjunction of counts and an absence respectively.

## Monitoring currencies (#16748)

Booked movements, amount bands and count features accept only an active ISO 4217 code in canonical upper case (`CurrencyCode.isCanonical`). A definition in a non-currency or a withdrawn code is refused when it is built; a ledger event carrying one takes the rejected path to the DLQ.

## Creator of a held payment (migration V21)

`payment_initiated_by` and `payment_initiator_person_id` on the case name who created the held payment, as the rail reported it. Only the held-payment intake writes them, once. That person can neither propose nor confirm the decision on the hold. NULL when no creator is stored; such a case can be blocked, not cleared.
