# Data

## Persistence model

This service owns **no OLTP / PostgreSQL database** and uses **no Flyway** — intentionally (ADR-0022). Its store of record is the **ClickHouse analytics warehouse**, database `openbank_analytics`. The DDL is source-controlled in `src/main/resources/clickhouse/V1__analytics_bronze_silver.sql` and is applied by an **operator** (or the future `ClickHouseAnalyticsSink` bootstrap), **not** by a migration runner.

The default `LoggingAnalyticsSink` needs no external system, so the service boots and is testable with zero infrastructure; the durable `ClickHouseAnalyticsSink` is activated by `openbank.analytics.sink.type=clickhouse`.

## Medallion layering

| Layer | Object | Engine | Purpose |
|---|---|---|---|
| **bronze** | `bronze_events` (table) | `ReplacingMergeTree(aggregate_version)` | Append-only **log of record** — one row per ingested envelope, duplicates tolerated (collapsed at merge/FINAL). |
| **silver** | `silver_current_state` (view) | view over bronze (`argMax`) | Current-state-per-aggregate, last-writer-wins, mirrors `AnalyticsProjections.latestPerAggregate`. |
| **silver** | `silver_history` (view) | view (`leadInFrame`) | SCD2 valid-from/valid-to version history per aggregate. |
| **silver** | `silver_as_of` (parameterised view) | view, `WHERE occurred_at <= {t}` | Point-in-time "report as-of" current state. |
| **gold** | `gold_daily_event_volume` (view) | view | Daily event-volume rollup per service/type — where BI dashboards point. |

## Operational / compliance tables

| Table | Engine | Retention (TTL) | Purpose |
|---|---|---|---|
| `bronze_events` | `ReplacingMergeTree(aggregate_version)`, `PARTITION BY toYYYYMM(occurred_at)` | **10 years** (floor, never lower) | The log of record. |
| `dead_letter_events` | `ReplacingMergeTree(failed_at)` | 1 year | Un-projectable / unknown-schema messages, quarantined (not dropped), idempotent on `content_hash`, replayable. |
| `backfill_audit` | `MergeTree` | 10 years | One row per recovery load (who/what/why + counts) — evidence a gap was deliberately filled. |
| `integrity_anchors` | `MergeTree` | **no TTL** (outlives every record) | Merkle root per sealed batch, chained to previous anchor — tamper-evidence (ADR-0023). Authoritative copy lives in WORM/S3 Object Lock; this is a queryable mirror. |
| `reload_proposals` | `ReplacingMergeTree(updated_at)` | 10 years | Maker-checker decision trail (PROPOSED→APPROVED/REJECTED/WITHDRAWN→EXECUTED). |

## `bronze_events` columns (selected)

| Column | Type | Notes |
|---|---|---|
| `event_id` | `UUID` | Dedupe key; bloom-filter index `idx_event_id`. |
| `aggregate_type` / `aggregate_id` | `LowCardinality(String)` / `String` | e.g. `ACCOUNT`, `PARTY`, `TRANSACTION`, `CONSENT`, `KYC_CASE`. |
| `aggregate_version` | `Int64` | `ReplacingMergeTree` version key (last-writer-wins). |
| `event_type`, `occurred_at`, `source_service`, `schema_version` | — | Event identity / provenance. |
| `actor_id`, `actor_type`, `trace_id` | `Nullable` | Provenance / tracing. |
| `ingest_source`, `batch_id`, `ingested_at` | — | Lineage: `STREAM` / `INITIAL_LOAD` / `BACKFILL` / `CORRECTION` + reload batch. |
| `record_hash` | `String` | Deterministic SHA-256 over row identity + content (tamper-evidence). |
| `payload` | `String` (JSON) | Event body, with the masking rules below applied. |

## PII handling

The masking rules below are applied by `PayloadMasker` to events stored in **bronze**, before the row is written: that layer is retained ≥10 years (GDPR Art. 25 data-protection-by-design). `dead_letter_events` holds the quarantined body without signed evidence.

Signed evidence (`signatureB64`, `signedPayloadB64`) is not masked but **left out**, from bronze as well as from `dead_letter_events`; its system of record is audit-service. This applies to events ingested from this version on.

JSON inside a string value follows the same rules, up to 4 levels; beyond that, or when such a value cannot be parsed and names one of these fields, the value is replaced by a marker. So is any string value over 262,144 characters, as received or as it would be stored.

For a message that cannot be projected, `dead_letter_events` holds the topic, partition, offset, size and the error class with its position instead of the body. `content_hash` is computed over the stored value.

| Field name (case-insensitive) | Masking strategy |
|---|---|
| `email`, `emailaddress` | `EMAIL` |
| `iban`, `accountnumber` | `IBAN` |
| `pan`, `cardnumber` | `PAN` |
| `phone`, `phonenumber`, `msisdn` | `PHONE` |
| `name`, `fullname`, `firstname`, `lastname` | `NAME` |
| `nationalid`, `birthnumber`, `rodnecislo`, `ssn` | `NATIONAL_ID` |

Masking is **conservative allow-by-default**: a recognised key is masked irreversibly; an unrecognised field passes through structurally (still carries analytic value). The retained `aggregateId` is a **pseudonym**, not a direct identifier.

## Retention & erasure

- **Bronze floor: 10 years** (`AnalyticsRetention.BRONZE_MINIMUM`; ClickHouse TTL set to match). This is a floor (raise, never lower) — deleting bronze is irreversible and forfeits recompute/reconcile.
- **Erasure** (GDPR Art. 17) is handled by `ErasureService` applying per-category `RetentionPolicies`: erasable categories are **crypto-shredded** (`VaultCryptoErasure` when `erasure.backend=vault`); categories under an AML/accounting statutory hold are **refused** with a documented legal basis (Art. 17(3)(b)). Sink-time masking already minimises the data held in bronze.

## Dead-letter topic of `analytics-events-in`

| Topic | Content | Retention |
|---|---|---|
| `openbank.dlq.analytics-sink.analytics-events-in` | the original record of a persistent sink write failure, parked as the producer's bytes; may contain party identifiers | 30 days |

See Operations for replay. The MCP channel has its own dead-letter topic, described below.

## Customer MCP channel (ADR-0384)

`mcp-channel-in` is separate from `analytics-events-in` and is disabled by default. It consumes three
explicit topics:

| Topic | Warehouse destination | Retention |
|---|---|---|
| `openbank.mcp.customer.tool-calls` | `silver_mcp_tool_calls`; never bronze | 90 days from `occurred_at` |
| `openbank.delegation.mcp-client-events` | allowlisted `MCP_CONNECTION` / `MCP_CLIENT` bronze envelopes | existing bronze policy |
| `openbank.delegation.payment-proposal-events` | allowlisted `PAYMENTPROPOSAL` bronze envelopes | existing bronze policy |

`gold_mcp_abuse_indicators` carries per-party measurements and also expires after 90 days. Other MCP
gold views aggregate across parties and do not expose `party_ref`. Synthetic rows remain visible and
filterable in silver, while gold baselines exclude them. Counts use event identity so at-least-once
redelivery does not double a call or proposal.

### Pseudonymisation and erasure

The source records may carry a raw party UUID on the authenticated internal Kafka hop. Before any MCP
warehouse write, `McpChannelConsumer` projects the record through `McpChannelProjection` and scans the
serialised result for that raw UUID. A surviving value is refused. Tool-call fields outside the exact
13-field `ToolCallFactV1` contract are rejected; lifecycle/proposal bodies use explicit allowlists.

For a party that has not been erased, `VaultPartyRefDeriver` computes a Transit HMAC-SHA-256 under
`<prefix>-mcp_party-<partyId>` (default prefix `analytics`) and stores only the resulting `party_ref`.
The key material stays in Vault/OpenBao. The in-memory reference cache expires after 15 minutes. A
`PARTY_ERASED` fact is honoured only on `openbank.party.events`; it erases the behavioural
`MCP_PARTY` subject, not the `PARTY` subject under KYC legal hold.

`ErasureService` writes `erased_subjects` and evicts the cache before destroying the Transit key.
Derivation checks the tombstone before and after key creation, and a racing creator destroys a key it
created after erasure. Later events for that party keep `party_ref = NULL`: countable, linked to
nobody. The tombstone deliberately contains the raw subject UUID, has **no TTL**, and is a
sink-internal compliance exception. It is not exposed through the reporting registry, a gold mart or
a per-party REST endpoint; direct ClickHouse and backup access must still be restricted operationally.

Malformed or superseded MCP records are quarantined with a redacted body and content hash, then ACKed.
This differs from a persistent Vault/ClickHouse failure: that NACKs to the configured SmallRye DLQ,
whose original record can contain the raw party UUID and whose retention is 30 days. See Operations.

### Governed reports

The admin-ui registry adds daily channel activity, reject mix, client scorecard, connection cohorts,
proposal funnel, abuse indicators, key reuse and grant bursts. `party_ref` leaves the registry only
for threshold-selected abuse rows. Thresholds are measurements, not fraud verdicts. There is no
read-sweep report because `ToolCallFactV1` carries neither page count nor requested window days.
The per-party REST activity lookup from the earlier ADR draft is not part of this consumer change.
