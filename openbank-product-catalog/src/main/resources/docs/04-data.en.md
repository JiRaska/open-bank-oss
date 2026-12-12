# Data

## Persistence status — read this first

The catalog is **backed by PostgreSQL** (ADR-0105 P1; it used to be an in-memory `ConcurrentHashMap`). There are:

- **Flyway migrations** in `db/migration` — `V1__init_products.sql` creates the document-shaped `products` table,
- a **reactive Panache** client for the app plus the JDBC driver Flyway migrates over,
- **persisted state** — the **15 canonical products** are seeded idempotently on first boot from the Kotlin `ProductSeed`, then live in the database.

The per-service governance manifest (`governance.yaml`, [ADR 0071](../../../../docs/adr/0071-governance-manifest-as-derived-data.md)) declares:

| Field | Declared value |
|---|---|
| `primaryDatastore` | `PostgreSQL` |
| `databaseName` | `openbank_products` |
| `dataDomain` | `core` |
| `dataLineageRole` | `producer` |
| `dataClassification` | `internal` |
| `retentionPolicy` | `indefinite` |
| `evidenceExported` | `false` |

The tables live in the `public` schema of the service's own `openbank_products` database.

## Logical data model

```mermaid
erDiagram
  PRODUCT ||--o{ FEE : "has many"
  PRODUCT ||--o{ TERMS_AND_CONDITIONS : "versioned"
  PRODUCT ||--o{ PRODUCT_VERSION : "history"
  PRODUCT ||--o| CARD_CONFIG : "optional"
  PRODUCT ||--o| MULTI_CURRENCY_CONFIG : "optional"
  PRODUCT ||--o| OVERDRAFT_CONFIG : "optional"
  PRODUCT ||--o| TERM_DEPOSIT_CONFIG : "optional"
  PRODUCT ||--o| SAVINGS_CONFIG : "optional"

  PRODUCT {
    string id PK "canonical UUID; prod-xxx is a legacy alias"
    string code UK "e.g. SAVINGS_STANDARD"
    string name
    string type "SAVINGS|CURRENT|LOAN|MORTGAGE|CREDIT_CARD|TERM_DEPOSIT|OVERDRAFT|INVESTMENT"
    string currency "ISO 4217"
    string status "DRAFT|ACTIVE|INACTIVE|DEPRECATED|ARCHIVED"
    boolean isPublic
    string version "semver, e.g. 2.1.0"
    date validFrom
    date validTo
    double baseRate "annual, e.g. 0.025"
    double fee "headline fee"
    double minBalance
    double maxBalance
    timestamptz createdAt
    timestamptz updatedAt
    long rowVersion "optimistic concurrency token"
  }

  FEE {
    string id PK
    string name
    string type "MONTHLY|TRANSACTION|PENALTY|ANNUAL|ONE_TIME|DAILY"
    double amount
    string currency
    string frequency
    boolean waivable
    string waiveCondition
  }
```

The model is the Kotlin domain in `domain/Product.kt`. PostgreSQL stores the complete representation in JSONB while canonical identity, lookup/filter fields and the optimistic row version remain relational and indexed.

The opt-in `fincrime-shadow` pack provides separate AML and fraud synthetic replay schemas.
An approval digest covers the candidate and baseline artifact pins, the replay digest and counts,
and the revision's effective date. AML and fraud use distinct human role and scope bindings.
Maker and checker identities use a derived issuer-and-subject key, so account renaming does not
change who authored the revision. Editing any approved field requires fresh approval. Catalog
publication preserves the revision for the SHADOW publisher to verify against recomputed replay.

The additive v2 model keeps identity, lifecycle, effective dates, locks and lookups relational:
`catalog_schemas`, `catalog_specifications`, `catalog_offerings`, immutable
`catalog_revisions`, exact `catalog_price_components NUMERIC(38,18)`, relationships, approvals,
append-only audit and outbox. Schema-governed content is JSONB. There is no `tenant_id`: ADR-0152
defines one regulated company per deployment.

## Seeded catalog (current fixture)

16 products spanning every `ProductType`: e.g. `SAVINGS_STANDARD`, `SAVINGS_PREMIUM`, `CURRENT_PERSONAL`, `CURRENT_BUSINESS`, `CURRENT_STUDENT`, `CURRENT_CZK`, `CURRENT_MULTICURRENCY_UMBRELLA`, `LOAN_PERSONAL_5Y`, `MORTGAGE_FIXED_20Y`, `CREDIT_CARD_CLASSIC`, `TERM_DEPOSIT_12M`, `TERM_DEPOSIT_6M_CZK`, `TERM_DEPOSIT_3M_CZK`, `OVERDRAFT_PERSONAL`, `SAVINGS_CZK`, `INVESTMENT_BASIC` (DRAFT, non-public).

## PII

The product catalog holds **reference data only — no personal data**. There is no customer identity, no party id, no account number, no balance. `dataClassification: internal` reflects this: product definitions and pricing are commercial/internal data, not PII. The fee schedule and product list are the most customer-facing artefacts but contain no personal data.

## Retention

`retentionPolicy: indefinite` — current product definitions are kept indefinitely. The embedded
legacy `versionHistory` remains informational because v1 mutates the current document. Published v2
revisions, approvals, audit and event envelopes are retained as immutable evidence. There is no GDPR
erasure dimension because there is no personal data (see [06 — Compliance](./06-compliance.md)).

## Migrations

| Migration | Status |
|---|---|
| `V1__init_products.sql` | Creates the canonical product table and indexes. |
| `V2__add_product_row_version.sql` | Adds the expand-only optimistic-concurrency token; old binaries ignore it. |
| `V3__add_generic_catalog_platform.sql` | Adds the v2 schema/specification/offering/revision, approval, audit and outbox model beside v1. |
| `V4__map_legacy_bank_products.sql` | Adds the canonical v1-to-v2 identity mapping without changing legacy rows. |
| `V5__complete_catalog_evidence_contract.sql` | Adds effective price ranges, mixed-version-safe outbox evidence and child immutability. |
| `V6__preserve_mixed_version_outbox_and_published_children.sql` | Restores old-writer outbox defaults first and closes published-child INSERT/relocation bypasses. |
| `V7__track_bank_v1_projection_revision.sql` | Records v1 and draft watermarks so one-sided rollback writes reconcile and two-sided drift fails closed. |
| `V8__order_catalog_outbox_for_cursor.sql` | Assigns immutable commit-safe cursor positions so reverse commits or clock changes cannot create a gap. |
| `V14__generic_revision_role_approvals.sql` | Renames the pension approval evidence to `catalog_revision_role_approvals` and `approval_digest` / `approved_effective_to` in place. Adds append-only `catalog_schema_approval_policies`. (ADR-0345) |
| `V15__price_component_role.sql` | Adds the nullable, CHECK-closed `role` (FEE, RATE, LIMIT, THRESHOLD) to `catalog_price_components`; a FEE must be an AMOUNT. Existing rows keep NULL and their revisions' content hashes are unchanged, because a component without a role serialises exactly as before (#13230). Rollback: drop the column. |
| `V16__revision_ir_signatures.sql` | Adds `catalog_revision_ir_signatures`: one immutable row per IR-bearing revision published through `publish-ir` — the canonical `revision_hash`, `key_id`, `algorithm`, the detached `signature` and `signed_at`. Rollback: drop the trigger, function and table, safe only while no consumer has pinned a signed revision. (ADR-0352) |
| `V25__revision_ir_signature_ml_dsa.sql` | Adds nullable `ml_dsa_key_id` and `ml_dsa_signature` to `catalog_revision_ir_signatures`: the additive ML-DSA-87 half of a dual-signed IR revision (ADR-0403 D5). Both are NULL on a classical-only row, and a CHECK requires both or neither. The V16 trigger still forbids UPDATE and DELETE, so a half cannot be added or stripped later. Rollback: drop the constraint and both columns. This is safe only while no row carries a half. |


## Catalog object conversion

Nested catalog objects retain their existing serialized field representation. The specialized object conversion keeps the same output contract; no catalog data migration or API version change is required.

## Reference offerings and classification schemas (ADR-0341)

The banking pack gains `deposit-v3`, `loan-v3` and `treasury-instrument-v1` schemas and the retirement pack gains `pension-savings-v3`, which carry the accounting and regulatory classification of an offering. A scheduled seeder, `CatalogReferenceOfferingSeeder`, creates the treasury own-dealing instrument offering (banking pack) and the CZ DPS and DIP pension offerings (from `catalog-seeds/retirement/cz-illustrative-offerings.json`, retirement pack), each only when its pack is enabled. Every offering is seeded with an open DRAFT revision under a system maker. A different human checker must publish it, so seeding never makes a revision pinnable by itself, and the pension values stay illustrative until legal and commercial review. The seeder is idempotent: an offering that already exists is left alone whatever the state of its revisions. It is controlled by `openbank.catalog.reference-offerings-enabled`, which is on by default and off in the standalone profile.

### Passport grant and account permit storage (ADR-0380)

The grant stores the bank, establishment, offering, country, mode, customer segment, channel,
approved pack digest, evidence and effective period. A permit binds an account operation and
its exact inputs. The issue and consume functions acquire the grant row lock. Revocation
updates the same row, so revocation and first consumption are ordered by PostgreSQL.
Only the exact operation can replay its prior receipt after a revocation. An unconsumed
permit expires after at most 30 seconds and cannot be consumed after revocation.

Staff use the passport-grant routes to propose, approve and revoke a grant. Both writing
roles require the catalogue scope on a verified, MFA-backed staff token. The database
compares the staff person identifiers, so a second login for the maker cannot approve.
Approval attests the immutable proposed evidence reference and pack digest. Account
integration and durable recovery are required before exposing a cross-border route.

The internal account endpoint accepts only the named account-service principal. On first
consumption a trusted, unexpired grant-to-subject evidence binding is required. The current
account route supports FOS home booking. Branch admission stays disabled pending branch
booking support. Testing provisions synthetic evidence. The production publisher is C4.

### Passport offering axes (V23, ADR-0394)

V23 replaces the literal CHECKs on `passport_grants` with reference data. `operating_models`
(`HOME`, `FOS`, `BRANCH`, each flagged `cross_border`) and `distribution_arrangements` (`DIRECT`,
`TIED_AGENT`, `CREDIT_INTERMEDIARY`, `EMBEDDED_PARTNER`, `WHITE_LABEL`) are tables, not enums. A
grant references its mode through a composite foreign key to `(code, cross_border)` with its own
`cross_border` pinned true, so a passport grant can never use `HOME`.

Each grant now records `home_country`, the licensed entity's home country taken from
`openbank.catalog.home-country`. CHECKs require both countries to be two uppercase letters and
refuse `host_country = home_country`, which replaces the single excluded literal of V17. Existing
rows were backfilled with the previous home country and `DIRECT`. During a mixed-version
rollout, writers that omit the new fields still create `CZ`/`DIRECT` grants. Confirm all
writers supply the new fields before configuring another home country.

Grants and permits gain nullable `distribution_arrangement` and `programme_id`; a null programme
means direct distribution, never unknown. A BEFORE INSERT trigger copies both onto a new permit
from its grant, and a BEFORE UPDATE trigger refuses any later change to them (SQLSTATE 23514,
`passport permit distribution is immutable`). The grant immutability trigger also covers
`home_country`, `distribution_arrangement` and `programme_id`. The rollback note is in the
migration header.
