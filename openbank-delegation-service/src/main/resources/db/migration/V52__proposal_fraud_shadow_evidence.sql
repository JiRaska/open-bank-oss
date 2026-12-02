-- ADR-0384 D5: fraud evidence recorded when the customer approves an MCP payment proposal.
-- SHADOW only: these columns are evidence on the approval record and never decide anything.
-- All nullable: legacy rows and non-approved rows carry none. No payee data and no score here.
-- (V51 is claimed by an open PR for statutory delegation operations; V52 avoids the collision.)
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
