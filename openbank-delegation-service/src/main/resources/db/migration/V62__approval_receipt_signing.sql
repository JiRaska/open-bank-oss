-- Version V62: V60 (audit chain head, #18009) is on main and V61 is held by #18040.
-- ADR-0401 D3: signed approval receipts. The approval transaction writes the receipt row PENDING
-- with the statement it will sign; a scheduled signer signs it AFTER commit. The table is its own
-- work queue (lease + per-row backoff, claimed with FOR UPDATE SKIP LOCKED, the V25 business-
-- signing shape), so there is no outbox table and no dispatcher cutover.
-- Rollback: stop the signer (openbank.delegation.receipt.signing-enabled=false); receipts are
-- evidence, so retain the table. Dropping it would first need
-- `DROP FUNCTION delegation_approval_receipt_no_delete(), delegation_approval_receipt_signed_immutable() CASCADE;`, after confirming no SIGNED
-- receipt has to be kept.
CREATE TABLE delegation_approval_receipts (
    -- No foreign key, deliberately: the only writer is the approval transaction, which inserts this
    -- row for the proposal it has just locked and updated, and proposals are never deleted (the
    -- table refuses DELETE and TRUNCATE by trigger). The signer only signs a receipt whose proposal
    -- was approved (it joins on the proposal's status), so an orphan could never be signed.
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
    -- When the row was marked SIGNED, from the database clock. Operational metadata, NOT evidence:
    -- it is not part of the signed body, which carries approvedAt.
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

-- No DELETE: a receipt is evidence of what the bank approved (as V38 for the proposals). A raising
-- trigger, not a DO INSTEAD NOTHING rule, so a DELETE can never report success while doing nothing.
CREATE FUNCTION delegation_approval_receipt_no_delete() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'approval receipts are append-only' USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_approval_receipt_no_delete
    BEFORE DELETE ON delegation_approval_receipts
    FOR EACH ROW EXECUTE FUNCTION delegation_approval_receipt_no_delete();

-- TRUNCATE bypasses row triggers, so it needs its own statement-level guard.
CREATE TRIGGER trg_approval_receipt_no_truncate
    BEFORE TRUNCATE ON delegation_approval_receipts
    FOR EACH STATEMENT EXECUTE FUNCTION delegation_approval_receipt_no_delete();

-- The approved statement is frozen at insertion. A PENDING receipt still permits queue
-- metadata updates and the transition to SIGNED. A SIGNED receipt permits no updates.
CREATE FUNCTION delegation_approval_receipt_signed_immutable() RETURNS trigger AS $$
BEGIN
    IF OLD.status = 'SIGNED' THEN
        RAISE EXCEPTION 'a signed approval receipt is immutable' USING ERRCODE = 'check_violation';
    END IF;
    IF (NEW.proposal_id, NEW.receipt_id, NEW.payload_sha256, NEW.mcp_client_id, NEW.grant_id,
        NEW.approved_at, NEW.audit_producer, NEW.audit_seq, NEW.audit_hash, NEW.synthetic, NEW.created_at)
        IS DISTINCT FROM
       (OLD.proposal_id, OLD.receipt_id, OLD.payload_sha256, OLD.mcp_client_id, OLD.grant_id,
        OLD.approved_at, OLD.audit_producer, OLD.audit_seq, OLD.audit_hash, OLD.synthetic, OLD.created_at) THEN
        RAISE EXCEPTION 'the approved receipt statement is immutable' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_approval_receipt_signed_immutable
    BEFORE UPDATE ON delegation_approval_receipts
    FOR EACH ROW EXECUTE FUNCTION delegation_approval_receipt_signed_immutable();
