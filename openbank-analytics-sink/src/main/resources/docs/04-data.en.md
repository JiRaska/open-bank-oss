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
| `payload` | `String` (JSON) | **PII-masked** event body — never raw PII. |

## PII handling

PII is **masked at the ingestion boundary** by `PayloadMasker`, before anything durable is written — the bronze layer is retained ≥10 years, so it must never hold raw identifiers (GDPR Art. 25 data-protection-by-design).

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
- **Erasure** (GDPR Art. 17) is handled by `ErasureService` applying per-category `RetentionPolicies`: erasable categories are **crypto-shredded** (`VaultCryptoErasure` when `erasure.backend=vault`); categories under an AML/accounting statutory hold are **refused** with a documented legal basis (Art. 17(3)(b)). Because only the pseudonymous id remains after sink-time masking, the residual data is already minimised.

## Customer MCP channel history (ADR-0384 D3, V18)

A separate channel, `mcp-channel-in`, ingests three topics. It is **off by default** and
`McpIngestPrerequisite` refuses to boot with it on unless the image was built with
`erasure.backend=vault` **and** `sink.type=clickhouse`: a build that cannot crypto-shred must not
collect party-keyed history.

| Topic | Lands in | Retention |
|---|---|---|
| `openbank.mcp.customer.tool-calls` | `silver_mcp_tool_calls` (never bronze) | 90 days (access log, ADR-0118) |
| `openbank.delegation.mcp-client-events` | `bronze_events` as `MCP_CONNECTION` / `MCP_CLIENT` | bronze floor |
| `openbank.delegation.payment-proposal-events` | `bronze_events` as `PAYMENTPROPOSAL` | bronze floor |

- **Party only as `party_ref`.** Every party id on these topics is replaced by
  `HMAC-SHA-256(Transit key analytics-mcp_party-<partyId>, partyId)`, computed by Vault/OpenBao;
  analytics-sink is the only key holder. The key is created on the first ingested event and nowhere
  else. Bodies are cut to an allowlist (no amount, no instruction hash, no executed-payment id, no
  tool arguments or responses), and a record whose serialised output still contains the raw id is
  quarantined with its body redacted.
- **Erasure.** party-service's `PARTY_ERASED` (already consumed on `openbank.party.events`) becomes an
  `ErasureService` request for `(MCP_PARTY, partyId)`. `MCP_PARTY` maps to the erasable
  `BEHAVIOURAL` category — `PARTY` is a KYC hold and would be refused. The order is fixed: tombstone
  in `erased_subjects`, evict the 15-minute ref cache, destroy the key. Ingest checks the tombstone
  before and after creating a key, so a racing event cannot resurrect one. Afterwards stored refs
  are unlinkable and the party's new events carry `party_ref = NULL`.
- **Synthetic (ADR-0252).** Silver keeps synthetic rows with `synthetic = 1`; every gold view filters
  `synthetic = 0`.
- **Gold** (registry ids in admin-ui `REPORT_REGISTRY`): `gold_mcp_channel_daily`
  (`mcp-channel-daily`), `gold_mcp_reject_mix_daily` (`mcp-reject-mix`), `gold_mcp_client_scorecard`
  (`mcp-client-scorecard`), `gold_mcp_connection_cohorts` (`mcp-connection-cohorts`),
  `gold_mcp_proposal_funnel` (`mcp-proposal-funnel`), `gold_mcp_abuse_indicators` (90-day TTL, the
  only object exposing `party_ref`, and only above a threshold, `mcp-abuse-indicators`),
  `gold_mcp_key_reuse` (`mcp-key-reuse`), `gold_mcp_grant_bursts` (`mcp-grant-bursts`).
