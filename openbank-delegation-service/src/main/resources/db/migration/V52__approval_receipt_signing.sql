-- ADR-0401 D3: signed approval receipts. The approval transaction writes the receipt row PENDING
-- with the statement it will sign, plus one signing-outbox row; a relay signs AFTER commit.
-- Rollback: stop the signing relay; receipts are evidence, so retain both tables, then drop
-- delegation_receipt_signing_outbox first and delegation_approval_receipts last.
CREATE TABLE delegation_approval_receipts (
    -- No foreign key: delegation_payment_proposals is append-only by trigger, and a referencing key
    -- would change how that table refuses TRUNCATE. The approval transaction writes both rows.
    proposal_id UUID PRIMARY KEY,
    receipt_id UUID NOT NULL UNIQUE,
    payload_sha256 CHAR(64) NOT NULL,
    mcp_client_id TEXT NOT NULL,
    grant_id UUID NOT NULL,
    approved_at TIMESTAMPTZ NOT NULL,
    audit_producer TEXT NOT NULL,
    audit_seq BIGINT NOT NULL CHECK (audit_seq > 0),
    audit_hash CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SIGNED')),
    kid TEXT,
    signed_body TEXT,
    signature TEXT,
    signed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((status = 'PENDING') = (signature IS NULL)),
    CHECK ((status = 'SIGNED') = (kid IS NOT NULL AND signed_body IS NOT NULL AND signed_at IS NOT NULL))
);

CREATE TABLE delegation_receipt_signing_outbox (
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

CREATE INDEX ix_delegation_receipt_signing_claim ON delegation_receipt_signing_outbox (created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
