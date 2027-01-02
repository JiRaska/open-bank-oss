# Data

## Schema

The service owns the PostgreSQL database `openbank_cards` (logical schema name `cards_schema` per `governance.yaml`; `dataClassification: restricted`, `dataLineageRole: producer`). Two tables: the `cards` aggregate and its transactional `card_outbox`.

```mermaid
erDiagram
  CARDS ||--o{ CARD_OUTBOX : "emits (by aggregate_id)"

  CARDS {
    uuid id PK
    varchar idempotency_key UK "unique, NOT NULL"
    uuid party_id "FK to party-svc, no DB FK"
    uuid account_id "FK to account-svc, no DB FK"
    varchar product_code
    varchar card_type "DEBIT|CREDIT|PREPAID|VIRTUAL"
    varchar network "VISA|MASTERCARD|AMEX|UNIONPAY"
    varchar masked_pan "last 4 only"
    varchar cardholder_name
    varchar embossed_name "max 26"
    date expiry_date
    varchar status "PENDING|ACTIVE|SUSPENDED|BLOCKED|EXPIRED|CANCELLED"
    bigint daily_limit_minor_units "default 500000"
    bigint monthly_limit_minor_units "default 5000000"
    char currency "ISO 4217, default CZK"
    text delivery_address
    timestamptz activated_at
    timestamptz blocked_at
    text blocked_reason
    timestamptz created_at
    timestamptz updated_at
  }

  CARD_OUTBOX {
    bigint id PK "BIGSERIAL"
    uuid event_id UK
    uuid aggregate_id "= card id"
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

Flyway, forward-only, `migrate-at-start: true`:

| Script | What it does |
|---|---|
| `V1__create_cards.sql` | `cards` table + indexes on `party_id`, `account_id`, `status`, `network`; table comment notes PCI DSS (PAN masked only) |
| `V2__create_card_outbox.sql` | `card_outbox` table + indexes on `(status, created_at)` and `aggregate_id` |
| `V3__hibernate_sequences.sql` | `CREATE SEQUENCE card_outbox_seq INCREMENT BY 50` — required because Hibernate Reactive/Panache allocates ids from `<table>_seq` while the table used `BIGSERIAL` and schema generation is `none` (rollback: `DROP SEQUENCE card_outbox_seq`) |

## Indexes

- `cards(idempotency_key)` — UNIQUE, drives the issue replay check
- `cards(party_id)` — list-by-party query
- `cards(account_id)` — list-by-account query
- `cards(status)` — status filtering
- `cards(network)` — network filtering
- `card_outbox(status, created_at ASC)` — dispatcher poll order
- `card_outbox(aggregate_id)` — per-card event lookup

## Retention

`governance.yaml` declares a **7-year** retention policy and `evidenceExported: true` for this service.

| Table | Retention | Reason |
|---|---|---|
| `cards` | 7 years (per `governance.yaml`); aligns with AML / financial-record obligations | card lifecycle evidence, dispute resolution |
| `card_outbox` | short-lived operational data (purged after successful delivery) | troubleshooting, replay |

> Note: an explicit outbox-purge job is not present in the code yet; outbox rows persist until a cleanup is added (operational follow-up).

## PII / sensitive fields

| Field | Classification | Handling |
|---|---|---|
| `masked_pan` | reduced cardholder data | only last 4 digits stored; **no full PAN / CVV / PIN anywhere** (PCI DSS scope minimisation) |
| `cardholder_name`, `embossed_name` | PII (identity) | restricted data class; not logged in plaintext |
| `party_id`, `account_id` | pseudonymised ids | foreign references, no DB FK |
| `delivery_address` | PII (location) | restricted; minimised |

The data classification for the whole store is **restricted** (`governance.yaml`). GDPR right-to-erasure is constrained by AML / financial-record retention (see [06 — Compliance](./06-compliance.md)).

## Consistency

The `cards` table is the **authoritative source** for card existence and state. `party_id` and `account_id` reference `party-service` and `account-service` respectively but carry **no database foreign key** — referential integrity is enforced at the application/process boundary, consistent with schema-per-service isolation. The outbox guarantees that downstream consumers eventually converge with the card state.

## Outbox retention (SENT rows)

`card_outbox` is a delivery buffer, not a record. Rows that reached the broker (`status = 'SENT'`) are deleted once their `sent_at` is older than `openbank.outbox.retention.sent-days` (default **7**), by libs-runtime's shared `OutboxSentRetentionJob` (ADR-0329, ADR-0327 D8). The repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`.

- Runs nightly (`openbank.outbox.retention.cron`, default `0 17 3 * * ?`) on every replica; each delete is bounded (`batch-size` 5 000, at most `max-batches` 200 per run), so a long-unpurged table drains over several nights.
- PENDING, FAILED, DISPATCHING and DEAD rows are never touched — DEAD rows are the producer-side DLQ.
- Replaying an event older than the window comes from the Kafka topic or audit-service, not from this table.
- Signals: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total`, and workflow liveness `outbox-sent-retention`.
- Opt-out: `openbank.outbox.retention.enabled=false` (logs a WARN at boot). Don't lower `sent-days` below what any reader of SENT rows needs.

## Lifecycle revision (V14)

Flyway adds `cards.lifecycle_version` with an initial value of zero. Every update advances this
counter once, including a status round trip, bulk erasure or mixed-version writer. Hibernate uses
the reviewed revision in the update predicate. A conflict rolls back the status and its outbox
event together. Deploy the migration first, allow all writers to adopt version checks, then enable
operator review. The schema may stay during application rollback. Removing V14 requires the queue
to be empty and every version-aware writer to have stopped. The migration records the SQL reversal.
