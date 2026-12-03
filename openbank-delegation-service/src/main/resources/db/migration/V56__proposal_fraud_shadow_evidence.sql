-- ADR-0384 D5: fraud evidence recorded when the customer approves an MCP payment proposal.
-- SHADOW only: these columns are evidence on the approval record and never decide anything.
-- All nullable: legacy rows and non-approved rows carry none. No payee data and no score here.
-- (V51-V55 are claimed by open PRs from parallel streams; V56 is this one.)
-- Rollback: the columns are additive and unread by any older binary; drop them only after the
-- code that writes them is reverted (ALTER TABLE ... DROP COLUMN fraud_evidence_status, ...).
ALTER TABLE delegation_payment_proposals
    ADD COLUMN fraud_evidence_status VARCHAR(32)
        CHECK (fraud_evidence_status IN ('ASSESSED', 'VERDICT_UNAVAILABLE')),
    ADD COLUMN fraud_mode VARCHAR(16) CHECK (fraud_mode IN ('SHADOW', 'ENFORCE')),
    ADD COLUMN fraud_verdict VARCHAR(16) CHECK (fraud_verdict IN ('ALLOW', 'CHALLENGE', 'REVIEW', 'DECLINE')),
    ADD COLUMN fraud_model_version VARCHAR(64),
    ADD COLUMN fraud_reasons VARCHAR(1024),
    ADD COLUMN fraud_unavailable_cause VARCHAR(32),
    ADD CONSTRAINT ck_proposal_fraud_evidence_shape CHECK (
        (fraud_evidence_status IS NULL AND fraud_mode IS NULL AND fraud_verdict IS NULL
            AND fraud_model_version IS NULL AND fraud_unavailable_cause IS NULL)
        OR (fraud_evidence_status = 'ASSESSED' AND fraud_mode IS NOT NULL AND fraud_verdict IS NOT NULL
            AND fraud_model_version IS NOT NULL AND fraud_unavailable_cause IS NULL)
        OR (fraud_evidence_status = 'VERDICT_UNAVAILABLE' AND fraud_mode IS NOT NULL AND fraud_verdict IS NULL
            AND fraud_unavailable_cause IS NOT NULL)
    );

-- V56 has not been applied to any environment (branch-only at the time of writing), so editing it
-- in place before merge is safe under the checksum rule.
-- Anomaly auto-pause provenance (security review on #18031). Who paused a SUSPENDED MCP grant is
-- kept apart from the free-text reason: AUTO_ANOMALY may be lifted by the customer with SCA, BANK
-- may not. A bank decision on an auto-paused grant moves it to BANK and bumps the revision, so a
-- customer approval bound to the earlier revision can never lift it.
ALTER TABLE delegation_grants
    ADD COLUMN pause_provenance VARCHAR(16) CHECK (pause_provenance IN ('AUTO_ANOMALY', 'BANK'));

CREATE FUNCTION delegation_guard_pause_provenance()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.status = 'ACTIVE' THEN
        NEW.pause_provenance := NULL;
        RETURN NEW;
    END IF;
    IF NEW.pause_provenance IS NOT DISTINCT FROM OLD.pause_provenance THEN
        RETURN NEW;
    END IF;
    -- Only an ACTIVE -> SUSPENDED transition may mark a pause as AUTO_ANOMALY.
    IF NEW.pause_provenance = 'AUTO_ANOMALY'
        AND NOT (OLD.status = 'ACTIVE' AND NEW.status = 'SUSPENDED') THEN
        RAISE EXCEPTION 'AUTO_ANOMALY provenance only on an ACTIVE -> SUSPENDED pause for %', OLD.id;
    END IF;
    -- A bank takeover of an existing pause is one-way and is a lifecycle step of its own. Revision
    -- arithmetic: a provenance-only UPDATE (SUSPENDED -> SUSPENDED) does not name `status` or
    -- `lifecycle_revision`, so V8's trigger (BEFORE UPDATE OF status, lifecycle_revision) does not
    -- fire; this trigger alone sets OLD + 1, exactly once. No writer sets BANK today: it is reserved
    -- and guarded (ADR-0384: operator revocation moves grants to REVOKED; the kill switch is
    -- client-level and does not touch grants).
    IF NEW.pause_provenance = 'BANK' AND OLD.status = 'SUSPENDED' AND NEW.status = 'SUSPENDED' THEN
        NEW.lifecycle_revision := OLD.lifecycle_revision + 1;
        RETURN NEW;
    END IF;
    IF OLD.pause_provenance = 'BANK' THEN
        RAISE EXCEPTION 'a bank hold on % is lifted only by reinstatement', OLD.id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_delegation_pause_provenance
    BEFORE UPDATE ON delegation_grants
    FOR EACH ROW
    EXECUTE FUNCTION delegation_guard_pause_provenance();
-- Rollback (provenance): drop the trigger and function, then the column, only after the resume
-- code is reverted; without the column every auto-pause becomes bank-only (fail closed).

-- Anomaly auto-pause reads (McpProposalActivityStore): "has this party proposed to this creditor
-- before the window" is a point lookup, and the per-grant hourly count is a range scan. Neither
-- reads a whole party history or table.
CREATE INDEX idx_payment_proposals_party_creditor
    ON delegation_payment_proposals (party_id, creditor_iban, created_at);
CREATE INDEX idx_payment_proposals_grant_created
    ON delegation_payment_proposals (grant_id, created_at);
