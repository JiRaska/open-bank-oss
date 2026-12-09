-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
--
-- V18 — customer MCP channel warehouse history (ADR-0384 D3, issue #16605 section 4)
--
-- WHAT LANDS WHERE.
--   * Tool-call facts (`openbank.mcp.customer.tool-calls`) are ACCESS LOGS under ADR-0118: they go to
--     `silver_mcp_tool_calls` with a 90-day TTL and never to `bronze_events`, whose 10-year TTL is a
--     floor (ADR-0022 §5).
--   * Connection lifecycle and payment-proposal events are delegation / instruction records and enter
--     `bronze_events` as usual; the silver views below read them back by aggregate type, which the
--     sink pins per topic (MCP_CONNECTION, MCP_CLIENT, PAYMENTPROPOSAL).
--
-- PARTY ONLY AS `party_ref`. The sink replaces every party id on these topics with a keyed HMAC under
-- a per-party Transit key (`<prefix>-mcp_party-<partyId>`). Erasure destroys the key, so stored refs
-- become permanently unlinkable while every count built on them stays correct. An erased party's NEW
-- events carry `party_ref = NULL`: counted, linked to nobody.
--
-- SYNTHETIC (ADR-0252). Silver keeps every row with its `synthetic` flag, so the synthetic journey is
-- visible and filterable there. Gold filters `synthetic = 0`, as V9 does for every baseline view —
-- removing that predicate is what the delivery check in ADR-0384 must catch.
--
-- RETENTION. The two objects that carry `party_ref` per row — `silver_mcp_tool_calls` and
-- `gold_mcp_abuse_indicators` — carry `TTL ... + INTERVAL 90 DAY`. The other gold views aggregate
-- across parties, carry no ref, and keep the warehouse default. `erased_subjects` has no TTL: it is
-- the compliance record that an erasure happened (ADR-0118 audit class) and must outlive the data.
--
-- DEDUPLICATION. Delivery is at-least-once and ReplacingMergeTree collapses duplicates only at merge
-- time, so every count over an event below is `uniqExact(event_id)` (or per-aggregate state), never
-- `count()`. The abuse table also deduplicates by event id; thresholds remain report parameters.

-- ── Tool calls ──────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS openbank_analytics.silver_mcp_tool_calls
(
    event_id       UUID,
    occurred_at    DateTime64(3, 'UTC'),
    ingested_at    DateTime64(3, 'UTC'),
    -- Every string column is a closed set or a bounded slug, folded at the sink
    -- (McpChannelProjection): an unknown value is 'other', never the raw value.
    client_id      LowCardinality(String),
    party_ref      Nullable(String),
    tool           LowCardinality(String),
    capability     LowCardinality(String),
    decision       LowCardinality(String),
    outcome        LowCardinality(String),
    reject_layer   LowCardinality(String),
    reject_reason  LowCardinality(String),
    latency_ms     UInt64,
    response_bytes UInt64,
    synthetic      UInt8 DEFAULT 0,
    schema_version UInt16 DEFAULT 1
)
ENGINE = ReplacingMergeTree(ingested_at)
PARTITION BY toYYYYMM(occurred_at)
ORDER BY (toDate(occurred_at), client_id, event_id)
TTL toDateTime(occurred_at) + INTERVAL 90 DAY;

-- ── Erasure tombstones (sink-internal; never exposed through the registry, Grafana or a mart) ──
CREATE TABLE IF NOT EXISTS openbank_analytics.erased_subjects
(
    aggregate_type LowCardinality(String),
    subject_id     String,
    erased_at      DateTime64(3, 'UTC')
)
ENGINE = ReplacingMergeTree(erased_at)
ORDER BY (aggregate_type, subject_id);

-- ── Silver: lifecycle and proposals, read back out of bronze ────────────────
CREATE OR REPLACE VIEW openbank_analytics.silver_mcp_connection_events AS
SELECT
    b.event_id                                                        AS event_id,
    b.occurred_at                                                     AS occurred_at,
    b.event_type                                                      AS event_type,
    upper(b.aggregate_type)                                           AS aggregate_type,
    b.aggregate_id                                                    AS aggregate_id,
    -- The state is the event type's suffix, so the view does not depend on the producer's prefix.
    multiIf(
        endsWith(b.event_type, 'Activated'), 'activated',
        endsWith(b.event_type, 'Revoked'), 'revoked',
        endsWith(b.event_type, 'Expired'), 'expired',
        endsWith(b.event_type, 'Unsuspended'), 'unsuspended',
        endsWith(b.event_type, 'Suspended'), 'suspended',
        endsWith(b.event_type, 'Reinstated'), 'reinstated',
        'other')                                                      AS state,
    coalesce(nullIf(JSONExtractString(b.payload, 'clientId'), ''),
             nullIf(JSONExtractString(b.payload, 'mcpClientId'), ''), 'none') AS client_id,
    nullIf(JSONExtractString(b.payload, 'partyRef'), '')              AS party_ref,
    nullIf(JSONExtractString(b.payload, 'reasonCode'), '')            AS reason_code,
    nullIf(JSONExtractString(b.payload, 'jktRef'), '')                AS jkt_ref,
    b.synthetic                                                       AS synthetic
FROM openbank_analytics.bronze_events AS b
WHERE upper(b.aggregate_type) IN ('MCP_CONNECTION', 'MCP_CLIENT');

CREATE OR REPLACE VIEW openbank_analytics.silver_mcp_proposal_events AS
SELECT
    b.event_id                                                   AS event_id,
    b.occurred_at                                                AS occurred_at,
    b.event_type                                                 AS event_type,
    b.aggregate_id                                               AS proposal_id,
    lower(JSONExtractString(b.payload, 'status'))                AS status,
    JSONExtractInt(b.payload, 'revision')                        AS revision,
    coalesce(nullIf(JSONExtractString(b.payload, 'mcpClientId'), ''), 'none') AS client_id,
    nullIf(JSONExtractString(b.payload, 'partyRef'), '')         AS party_ref,
    JSONExtractString(b.payload, 'operationType')                AS operation_type,
    JSONExtractString(b.payload, 'currency')                     AS currency,
    b.synthetic                                                  AS synthetic
FROM openbank_analytics.bronze_events AS b
WHERE upper(b.aggregate_type) = 'PAYMENTPROPOSAL';

-- ── Gold: daily channel activity per client and tool ────────────────────────
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_channel_daily AS
SELECT
    toDate(occurred_at)                         AS day,
    client_id,
    tool,
    uniqExact(event_id)                         AS calls,
    uniqExactIf(event_id, decision = 'deny')    AS denied,
    uniqExactIf(event_id, outcome IN ('error', 'unavailable')) AS errors,
    uniqExact(party_ref)                        AS active_parties,
    quantileExact(0.95)(latency_ms)             AS p95_latency_ms,
    sum(response_bytes)                         AS response_bytes
FROM openbank_analytics.silver_mcp_tool_calls FINAL
WHERE synthetic = 0
GROUP BY day, client_id, tool;

-- ── Gold: the deny / throttle mix ───────────────────────────────────────────
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_reject_mix_daily AS
SELECT
    toDate(occurred_at)  AS day,
    client_id,
    reject_layer,
    reject_reason,
    uniqExact(event_id)  AS rejects
FROM openbank_analytics.silver_mcp_tool_calls
WHERE synthetic = 0
  AND (decision = 'deny' OR outcome = 'rejected' OR reject_layer != 'none')
GROUP BY day, client_id, reject_layer, reject_reason;

-- ── Gold: per-client daily scorecard ────────────────────────────────────────
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_client_scorecard AS
SELECT
    day,
    client_id,
    sum(calls)               AS calls,
    sum(rejects)             AS rejects,
    sum(active_parties)      AS active_parties,
    sum(grants_activated)    AS grants_activated,
    sum(grants_ended)        AS grants_ended,
    sum(proposals_created)   AS proposals_created,
    sum(proposals_approved)  AS proposals_approved,
    sum(proposals_rejected)  AS proposals_rejected
FROM
(
    SELECT toDate(occurred_at) AS day, client_id,
           uniqExact(event_id) AS calls,
           uniqExactIf(event_id, decision = 'deny' OR reject_layer != 'none') AS rejects,
           uniqExact(party_ref) AS active_parties,
           toUInt64(0) AS grants_activated, toUInt64(0) AS grants_ended,
           toUInt64(0) AS proposals_created, toUInt64(0) AS proposals_approved, toUInt64(0) AS proposals_rejected
    FROM openbank_analytics.silver_mcp_tool_calls
    WHERE synthetic = 0
    GROUP BY day, client_id
    UNION ALL
    SELECT toDate(occurred_at) AS day, client_id,
           toUInt64(0), toUInt64(0), toUInt64(0),
           uniqExactIf(aggregate_id, state = 'activated'),
           uniqExactIf(aggregate_id, state IN ('revoked', 'expired')),
           toUInt64(0), toUInt64(0), toUInt64(0)
    FROM openbank_analytics.silver_mcp_connection_events
    WHERE synthetic = 0 AND upper(aggregate_type) = 'MCP_CONNECTION'
    GROUP BY day, client_id
    UNION ALL
    SELECT toDate(occurred_at) AS day, client_id,
           toUInt64(0), toUInt64(0), toUInt64(0), toUInt64(0), toUInt64(0),
           uniqExactIf(proposal_id, status = 'pending'),
           uniqExactIf(proposal_id, status = 'approved'),
           uniqExactIf(proposal_id, status = 'rejected')
    FROM openbank_analytics.silver_mcp_proposal_events
    WHERE synthetic = 0
    GROUP BY day, client_id
)
GROUP BY day, client_id;

-- ── Gold: connection cohorts by activation week ─────────────────────────────
-- One row per (cohort week, client, end state, reason). `end_state = 'active'` is the retained
-- share; revoked/expired carry the producer's closed `reasonCode`.
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_connection_cohorts AS
SELECT
    toMonday(activated_at)                            AS cohort_week,
    client_id,
    end_state,
    reason_code,
    count()                                           AS connections,
    avgIf(dateDiff('day', activated_at, ended_at), end_state != 'active') AS avg_days_to_end
FROM
(
    SELECT
        aggregate_id                                                    AS grant_id,
        any(client_id)                                                  AS client_id,
        minIf(occurred_at, state = 'activated')                         AS activated_at,
        maxIf(occurred_at, state IN ('revoked', 'expired'))             AS ended_at,
        if(countIf(state IN ('revoked', 'expired')) = 0, 'active',
           argMaxIf(state, occurred_at, state IN ('revoked', 'expired'))) AS end_state,
        coalesce(argMaxIf(reason_code, occurred_at, state IN ('revoked', 'expired')), 'none') AS reason_code
    FROM openbank_analytics.silver_mcp_connection_events
    WHERE synthetic = 0 AND upper(aggregate_type) = 'MCP_CONNECTION'
    GROUP BY aggregate_id
    HAVING countIf(state = 'activated') > 0
)
GROUP BY cohort_week, client_id, end_state, reason_code;

-- ── Gold: proposal funnel and time-to-decision ──────────────────────────────
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_proposal_funnel AS
SELECT
    toDate(created_at)                                         AS day,
    client_id,
    count()                                                    AS created,
    countIf(decided_at IS NOT NULL)                            AS decided,
    countIf(ever_approved)                                     AS approved,
    countIf(final_status = 'rejected')                         AS rejected,
    countIf(final_status = 'expired')                          AS expired,
    countIf(final_status = 'executed')                         AS executed,
    countIf(final_status = 'execution_failed')                 AS execution_failed,
    quantileExactIf(0.5)(dateDiff('second', created_at, decided_at), decided_at IS NOT NULL)  AS p50_decision_seconds,
    quantileExactIf(0.95)(dateDiff('second', created_at, decided_at), decided_at IS NOT NULL) AS p95_decision_seconds
FROM
(
    SELECT
        proposal_id,
        any(client_id)                                                        AS client_id,
        minIf(occurred_at, status = 'pending')                                AS created_at,
        if(countIf(status IN ('approved', 'rejected')) = 0, NULL,
           minIf(occurred_at, status IN ('approved', 'rejected')))            AS decided_at,
        countIf(status IN ('approved', 'executed', 'execution_failed')) > 0   AS ever_approved,
        argMax(status, (revision, occurred_at))                               AS final_status
    FROM openbank_analytics.silver_mcp_proposal_events
    WHERE synthetic = 0
    GROUP BY proposal_id
    HAVING countIf(status = 'pending') > 0
)
GROUP BY day, client_id;

-- ── Gold: abuse indicators (measurements, not judgements — V15's posture) ───
-- Per-party rows carry `party_ref`, hence the 90-day TTL. Thresholds are registry parameters, not
-- part of the table. ReplacingMergeTree plus event-id counts prevents at-least-once duplicates from
-- overstating a measurement. ToolCallFactV1 has no pageCount/windowDays, so no read-sweep indicator
-- is invented from fields the producer does not publish.
CREATE TABLE IF NOT EXISTS openbank_analytics.gold_mcp_abuse_indicators
(
    day        Date,
    indicator  LowCardinality(String),
    client_id  LowCardinality(String),
    party_ref  String,
    event_id   UUID,
    ingested_at DateTime64(3, 'UTC')
)
ENGINE = ReplacingMergeTree(ingested_at)
PARTITION BY toYYYYMM(day)
ORDER BY (indicator, event_id)
TTL day + INTERVAL 90 DAY;

CREATE MATERIALIZED VIEW IF NOT EXISTS openbank_analytics.gold_mcp_abuse_indicators_calls_mv
TO openbank_analytics.gold_mcp_abuse_indicators AS
-- Keep party_ref filtering in an inner SELECT: an outer assumeNotNull alias would shadow the column
-- and turn erased parties into blank-ref rows. Separate MVs avoid ClickHouse's UNION ALL trigger
-- semantics: the real-warehouse IT proved that the deny branch did not emit a row.
SELECT
    toDate(occurred_at)          AS day,
    'calls_per_party'            AS indicator,
    client_id,
    assumeNotNull(party_ref)     AS party_ref,
    event_id,
    ingested_at
FROM
(
    SELECT occurred_at, client_id, party_ref, event_id, ingested_at
    FROM openbank_analytics.silver_mcp_tool_calls
    WHERE synthetic = 0 AND party_ref IS NOT NULL
);

CREATE MATERIALIZED VIEW IF NOT EXISTS openbank_analytics.gold_mcp_abuse_indicators_denies_mv
TO openbank_analytics.gold_mcp_abuse_indicators AS
SELECT
    toDate(occurred_at)          AS day,
    'denies_per_party'           AS indicator,
    client_id,
    assumeNotNull(party_ref)     AS party_ref,
    event_id,
    ingested_at
FROM
(
    SELECT occurred_at, client_id, party_ref, decision, event_id, ingested_at
    FROM openbank_analytics.silver_mcp_tool_calls
    WHERE synthetic = 0 AND party_ref IS NOT NULL AND decision = 'deny'
);

CREATE MATERIALIZED VIEW IF NOT EXISTS openbank_analytics.gold_mcp_abuse_indicators_proposals_mv
TO openbank_analytics.gold_mcp_abuse_indicators AS
SELECT
    toDate(occurred_at)                                                   AS day,
    'proposals_created_per_party'                                         AS indicator,
    coalesce(nullIf(JSONExtractString(payload, 'mcpClientId'), ''), 'none') AS client_id,
    JSONExtractString(payload, 'partyRef')                                AS party_ref,
    event_id                                                               AS event_id,
    ingested_at                                                            AS ingested_at
FROM openbank_analytics.bronze_events
WHERE upper(aggregate_type) = 'PAYMENTPROPOSAL'
  AND event_type = 'PaymentProposalCreated'
  AND synthetic = 0
  AND JSONExtractString(payload, 'partyRef') != '';

-- Key reuse: one producer-keyed token thumbprint ref bound to more than one party. No party_ref out.
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_key_reuse AS
SELECT
    jkt_ref,
    any(client_id)               AS client_id,
    uniqExact(party_ref)         AS distinct_parties,
    min(occurred_at)             AS first_seen,
    max(occurred_at)             AS last_seen
FROM openbank_analytics.silver_mcp_connection_events
WHERE synthetic = 0 AND jkt_ref IS NOT NULL AND party_ref IS NOT NULL
GROUP BY jkt_ref;

-- Grant bursts: new connections per client per 10-minute window.
CREATE OR REPLACE VIEW openbank_analytics.gold_mcp_grant_bursts AS
SELECT
    toStartOfInterval(occurred_at, INTERVAL 10 MINUTE) AS window_start,
    client_id,
    uniqExact(aggregate_id)                            AS new_grants
FROM openbank_analytics.silver_mcp_connection_events
WHERE synthetic = 0 AND upper(aggregate_type) = 'MCP_CONNECTION' AND state = 'activated'
GROUP BY window_start, client_id;
