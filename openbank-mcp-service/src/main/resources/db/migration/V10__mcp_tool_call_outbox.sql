-- ADR-0384 D2. Plain outbox for the customer-channel tool-call fact (telemetry, not audit):
-- no chain head and no per-producer lock, so it never waits on the V9 audit chain.
-- Rollback: stop accepting facts and let the telemetry backlog drain or expire. Stop the
-- telemetry workers before dropping mcp_tool_call_outbox. The audit tables are unaffected.
CREATE TABLE mcp_tool_call_outbox (
    id BIGSERIAL PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    payload TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    claimed_at TIMESTAMPTZ,
    claim_token UUID,
    next_attempt_at TIMESTAMPTZ,
    sent_at TIMESTAMPTZ,
    synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX ix_mcp_tool_call_outbox_claim ON mcp_tool_call_outbox (created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
CREATE INDEX ix_mcp_tool_call_outbox_sent ON mcp_tool_call_outbox (sent_at) WHERE status = 'SENT';

CREATE INDEX ix_mcp_tool_call_outbox_unsent_retention ON mcp_tool_call_outbox (created_at, id) WHERE status <> 'SENT';
