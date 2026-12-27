# Data

## Datastore

Dedicated PostgreSQL database `openbank_parties` (reactive PostgreSQL client + JDBC for Flyway). Hibernate ORM schema generation is **off** (`generation: none`) — Flyway owns the schema and runs `migrate-at-start`.

```mermaid
erDiagram
  PARTIES ||--o{ PARTY_DOCUMENTS : "has many"
  PARTIES ||--o{ PARTY_OUTBOX : "emits (via party_id = aggregate_id)"

  PARTIES {
    bigint id PK "BIGSERIAL"
    uuid party_id UK "domain identity"
    varchar party_type "INDIVIDUAL|SOLE_TRADER|COMPANY|TRUST"
    varchar status "PENDING_KYC|ACTIVE|SUSPENDED|CLOSED"
    varchar legal_name
    varchar trading_name
    varchar date_of_birth
    varchar nationality "ISO-3"
    varchar tax_id
    varchar registration_number
    varchar email UK
    varchar phone
    varchar address_line1
    varchar address_line2
    varchar address_city
    varchar address_postal_code
    char address_country_code
    varchar kyc_status "NOT_STARTED|IN_PROGRESS|APPROVED|REJECTED|EXPIRED"
    varchar aml_status "NOT_SCREENED|CLEARED|BLOCKED"
    boolean pep_flag
    varchar risk_rating "LOW|MEDIUM|HIGH"
    varchar fatca_status
    varchar crs_status
    timestamptz gdpr_consent_at
    timestamptz data_retention_until
    timestamptz next_review_due
    timestamptz deleted_at
    timestamptz created_at
    timestamptz updated_at
  }

  PARTY_DOCUMENTS {
    bigint id PK
    uuid document_id UK
    uuid party_id FK "REFERENCES parties(party_id)"
    varchar document_type
    varchar document_number
    char issuing_country
    varchar expiry_date
    timestamptz verified_at
    timestamptz created_at
  }

  PARTY_OUTBOX {
    bigint id PK
    uuid event_id UK
    uuid aggregate_id "= party_id"
    varchar event_type
    text payload "JSON"
    varchar status "PENDING|SENT|FAILED-style"
    integer attempt_count
    timestamptz sent_at
    text last_error
    timestamptz created_at
    timestamptz updated_at
  }
```

## Migrations

Flyway, immutable forward-only scripts (`db/migration/`):

| Script | What it does |
|---|---|
| `V1__create_parties.sql` | `parties` + `party_documents` tables, base indexes (email, status, party_id FK), schema grants |
| `V2__compliance_fields.sql` | AML/GDPR/CNB columns: PEP flag & category, sanctions check metadata, GDPR consent, marketing consent, data-retention-until, onboarding channel/agent, risk rating + review dates, FATCA/CRS status, soft-delete (`deleted_at`/`deletion_reason`) on both tables; PEP/risk/review/sanctions/deleted indexes; column COMMENTs citing the regulation |
| `V3__create_party_outbox.sql` | `party_outbox` table + `(status, created_at)` and `(aggregate_id)` indexes |
| `V4__gdpr_erasure_index.sql` | indexes on `status` and `updated_at` (erasure sweep support) |
| `V5__hibernate_sequences.sql` | Hibernate `*_SEQ` sequences (INCREMENT BY 50) — superseded |
| `V6__fix_hibernate_sequences.sql` | drops the quoted-uppercase sequences, recreates lowercase `*_seq` |
| `V7__party_name_search_trgm.sql` | `pg_trgm` extension + GIN trigram indexes on `lower(legal_name)` and `lower(trading_name)` (ADR-0055 bounded name search) |
| `V8__party_aml_status.sql` | adds `aml_status` (default `NOT_SCREENED`) — second key of the activation gate |

> Per the project rule: **never rewrite a migration that has been applied to a live DB** (checksum mismatch → startup fail). V5→V6 is an example of fixing-forward rather than editing V5.

## Indexes

- `parties(email)` — UNIQUE + secondary `idx_parties_email` (duplicate check, lookup)
- `parties(status)` — list-by-status / funnel
- `parties(updated_at)` — erasure / review sweeps
- `idx_parties_legal_name_trgm`, `idx_parties_trading_name_trgm` — GIN trigram, name search
- `idx_parties_pep` (partial WHERE pep_flag), `idx_parties_risk`, `idx_parties_review` (partial), `idx_parties_sanctions`, `idx_parties_deleted` (partial) — AML/compliance queries
- `party_documents(party_id)` — list documents
- `party_outbox(status, created_at)` — dispatcher poll; `party_outbox(aggregate_id)` — per-party event lookup

## PII fields (GDPR)

| Field | Classification |
|---|---|
| `legal_name`, `trading_name` | PII (direct identifier) |
| `email`, `phone` | PII (contact) |
| `address_*` | PII (location) |
| `date_of_birth`, `nationality`, `tax_id`, `registration_number` | PII (identity) |
| `party_id` | pseudonymous identifier |
| `pep_flag`, `risk_rating`, `fatca_status`, `crs_status` | special compliance metadata |

The service data classification is **restricted** (`governance.yaml`). `tax_id` may contain a **birth number (rodné číslo)** and is stored in clear until the encryption rollout completes; see `06-compliance.md`, Data minimisation.

| Column (V32) | Content |
|---|---|
| `tax_id_ciphertext` | Transit envelope, sealed with the party id as associated data |
| `tax_id_blind_index`, `tax_id_index_key_version` | keyed HMAC of the normalised value, for the exact search |
| `tax_id_verified_at` | when the ciphertext was opened and compared equal to `tax_id` |

## Erasure (GDPR Art. 17)

`PartyRepositoryImpl.anonymize(id)` in a transaction:
- `legal_name = "ANONYMIZED"`
- `email = "erased-<random-uuid>@erased.invalid"` (keeps the UNIQUE constraint satisfiable, non-correlatable)
- `phone, phone_hash, trading_name, date_of_birth, nationality, tax_id*, rc_*, registration_number, legal_form, registration_country, address_*` → null
- `consent_marketing_updated_at, onboarding_agent_id` → null; `consent_marketing`, `discoverable` and `marketing_consent` → false
- `status = CLOSED`, `updated_at = now()`

The row is **not anonymous** afterwards. It keeps its id and `kyc_status, aml_status, risk_rating, risk_rated_at, last_review_at, next_review_due, sanctions_*, pep_*, fatca_status, crs_status, consent_gdpr, consent_captured_at, gdpr_consent_*`,
because no retention period is decided for them, and the erasure reports it as `RETAINED_PENDING_DECISION`. The full list per
column is `columns` in `openbank-libs/governance/erasure-handling.yaml`; `PartyErasureIT` compares it with the table.

The erasure does not remove the sign-in account at the identity provider. `keycloak_sub`, the link to it, is kept until
that account is removed, because it can be the only way to find it.

The same transaction deletes uploaded files, saved payees and the marketing-consent projection, records which
services have to answer, and writes `PARTY_ERASED` to the outbox. It refuses while the party has an open account,
open credit, an unfinished protected-account request or a legal hold.

`party_documents`, `party_aml_profiles`, `party_mandates`, `party_statutory_representation_rules` and
`mcp_native_passkey_age_exception_audit` are **kept**, because no retention period is decided for them. The
erasure reports each as `RETAINED_PENDING_DECISION`.

| Table | Content |
|---|---|
| `party_erasure_holds` | Legal holds with a reason code and a case number |
| `party_erasure_requests` | Latest erasure of a party and the services that have to answer |
| `party_erasure_outcomes` | Every answer of each service, one per erasure: datasets, actions and counts, no personal data |

### How to read the erasure report

For each new request, party-service records which services must answer. It counts its own report and waits for
the following services on `openbank.party.erasure-outcomes`. In `GET /api/v1/parties/{id}/erasure`,
`allExpectedAnswered` means that all expected reports arrived. A report can include retained records.
Services listed in `notCovered` fall outside that count.

| Reporting service | What its answer means |
|---|---|
| `openbank-consent-service` | Keeps the consent and linked accounts for five years after expiry. Retention of IP addresses, user agents and contact suppressions is undecided. |
| `openbank-campaign-service` | Stops active journeys and deletes queued work that can still enrol the party. Keeps the contact history pending a retention decision. |
| `openbank-loyalty-service` | Replaces the party identifier in the points ledger and benefit grants. The entries remain. |
| `openbank-referral-service` | Anonymises the erased person in either role. The other participant keeps their records. |
| `openbank-document-service` | Keeps documents with a completed signature for ten years. Reports other documents and signing sessions as pending a retention decision. |
| `openbank-pension-service` | Keeps pension records pending a retention decision. An employer match alone does not include the employee’s contract. |
| `openbank-lending-service` | Keeps loans and the applications that led to them for seven years after closure or write-off. Other applications and decline reviews await a retention decision. |
| `openbank-dispute-service` | Keeps disputes, evidence, timelines and linked complaints pending a decision on the conflicting retention periods. |

## Retention

| Data | Retention | Reason |
|---|---|---|
| `parties` (active relationship) | ongoing | system of record |
| `parties` (closed/erased) | per AML retention (`data_retention_until`; `governance.yaml` declares 10 years; GDPR `retention-days=2555` ≈ 7 years configured) | AMLD record-keeping overrides GDPR erasure of the relationship fact |
| `party_documents` | with the party (soft-delete support via `deleted_at`) | KYC evidence |
| `party_outbox` | until SENT + troubleshooting window | replay / audit |

> The 10-year (`governance.yaml`) vs 2555-day (`openbank.gdpr.retention-days`) values are two different knobs — declared policy vs the configured property default. Reconcile before go-live (TBD).

## Statutory representation evidence

Party stores an immutable revision tied to an attestation ID and rule-text
hash. It records the exact threshold, office requirements, eligible human party
IDs and the matching statutory mandates. The mandate digest binds the case's shared
agreement ceremony reference to each separate verified human. The latest published revision is
available to delegation-service when those mandates are still active. The
consumer must also check the source attestation with KYB before using it.
