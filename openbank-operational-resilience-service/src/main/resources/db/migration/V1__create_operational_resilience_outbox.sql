-- Rollback: stop writers and dispatcher, reconcile pending events with the audit destination,
-- then drop operational_resilience_outbox. Dropping pending rows loses audit evidence.
CREATE SEQUENCE operational_resilience_outbox_seq INCREMENT BY 50;
CREATE TABLE operational_resilience_outbox (
    id BIGINT PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL,
    payload TEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    claimed_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    sent_at TIMESTAMPTZ,
    last_error TEXT,
    synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT operational_resilience_outbox_status CHECK (status IN ('PENDING', 'DISPATCHING', 'FAILED', 'SENT', 'DEAD')),
    CONSTRAINT operational_resilience_outbox_attempt_count CHECK (attempt_count >= 0)
);
CREATE INDEX ix_operational_resilience_outbox_claim
    ON operational_resilience_outbox(created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
CREATE INDEX ix_operational_resilience_outbox_inflight_aggregate
    ON operational_resilience_outbox(aggregate_id, created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
