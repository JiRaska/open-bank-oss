-- ADR-0401 D5 / ADR-0323: delegation-service's producer-side hash-linked audit chain.
-- The chain head survives the purge of acknowledged outbox rows.
-- Rollback: stop the writer and relay, drain and retain all evidence, then drop
-- delegation_audit_outbox and delegation_audit_chain_head together. Never reset a continuing producer.
CREATE TABLE delegation_audit_chain_head (
    producer TEXT PRIMARY KEY,
    seq BIGINT NOT NULL CHECK (seq >= 0),
    prev_hash CHAR(64) NOT NULL,
    hash CHAR(64) NOT NULL
);

CREATE TABLE delegation_audit_outbox (
    id BIGSERIAL PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    aggregate_id UUID NOT NULL,
    chain_seq BIGINT NOT NULL CHECK (chain_seq > 0),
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
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (aggregate_id, chain_seq)
);

CREATE INDEX ix_delegation_audit_outbox_claim ON delegation_audit_outbox (chain_seq, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
