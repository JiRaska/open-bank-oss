-- ADR-0401 D3: signed approval receipts. The approval transaction writes the receipt row PENDING
-- PROVISIONAL version V62 (after V61): renumber to the next free versions above main just before arming.
-- with the statement it will sign; a scheduled signer signs it AFTER commit. The table is its own
-- work queue (lease + per-row backoff, claimed with FOR UPDATE SKIP LOCKED, the V25 business-
-- signing shape), so there is no outbox table and no dispatcher cutover.
-- Rollback: stop the signer (openbank.delegation.receipt.signing-enabled=false); receipts are
-- evidence, so retain the table.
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
    -- Work-queue state, meaningful only while PENDING.
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    lease_owner UUID,
    lease_until TIMESTAMPTZ,
    last_error TEXT,
    synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((status = 'PENDING') = (signature IS NULL)),
    CHECK ((status = 'SIGNED') = (kid IS NOT NULL AND signed_body IS NOT NULL AND signed_at IS NOT NULL))
);

CREATE INDEX ix_delegation_approval_receipts_pending ON delegation_approval_receipts (created_at)
    WHERE status = 'PENDING';
