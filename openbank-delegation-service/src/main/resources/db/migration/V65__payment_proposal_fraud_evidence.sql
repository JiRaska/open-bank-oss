-- SPDX-License-Identifier: Apache-2.0
-- ADR-0384 D5: minimised approval-time fraud evidence, including explicit unavailability.
-- The shadow verdict is evidence only and never participates in a lifecycle guard.
-- Rollback: FIRST deploy the pre-V65 service image (its entity does not select these columns), THEN a
-- forward migration drops trg_payment_proposal_fraud_evidence_guard, its function, constraint and columns.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delegation_payment_proposals
    ADD COLUMN fraud_evidence_status VARCHAR(24),
    ADD COLUMN fraud_verdict VARCHAR(16),
    ADD COLUMN fraud_rule_version VARCHAR(64),
    ADD COLUMN fraud_shadow_verdict VARCHAR(16),
    ADD COLUMN fraud_shadow_score INTEGER,
    ADD COLUMN fraud_shadow_reasons VARCHAR(1100),
    ADD COLUMN fraud_shadow_model_version VARCHAR(64),
    ADD COLUMN fraud_unavailable_cause VARCHAR(32);

ALTER TABLE delegation_payment_proposals
    ADD CONSTRAINT payment_proposal_fraud_evidence_shape CHECK (
        (fraud_evidence_status IS NULL
            AND fraud_verdict IS NULL AND fraud_rule_version IS NULL
            AND fraud_shadow_verdict IS NULL AND fraud_shadow_score IS NULL
            AND fraud_shadow_reasons IS NULL AND fraud_shadow_model_version IS NULL
            AND fraud_unavailable_cause IS NULL)
        OR (fraud_evidence_status = 'ASSESSED'
            AND fraud_verdict IN ('ALLOW', 'CHALLENGE', 'REVIEW', 'DECLINE')
            AND fraud_rule_version IS NOT NULL AND length(fraud_rule_version) BETWEEN 1 AND 64
            AND fraud_shadow_verdict IN ('ALLOW', 'CHALLENGE', 'REVIEW', 'DECLINE')
            AND fraud_shadow_score BETWEEN 0 AND 100
            AND fraud_shadow_reasons IS NOT NULL
            AND fraud_shadow_model_version IS NOT NULL
            AND length(fraud_shadow_model_version) BETWEEN 1 AND 64
            AND fraud_unavailable_cause IS NULL)
        OR (fraud_evidence_status = 'VERDICT_UNAVAILABLE'
            AND fraud_verdict IS NULL AND fraud_rule_version IS NULL
            AND fraud_shadow_verdict IS NULL AND fraud_shadow_score IS NULL
            AND fraud_shadow_reasons IS NULL AND fraud_shadow_model_version IS NULL
            AND fraud_unavailable_cause IN ('TIMEOUT', 'ERROR', 'MALFORMED_RESPONSE'))
    );

CREATE FUNCTION payment_proposal_fraud_evidence_guard() RETURNS trigger AS $$
BEGIN
    IF ROW(NEW.fraud_evidence_status, NEW.fraud_verdict, NEW.fraud_rule_version,
           NEW.fraud_shadow_verdict, NEW.fraud_shadow_score, NEW.fraud_shadow_reasons,
           NEW.fraud_shadow_model_version, NEW.fraud_unavailable_cause)
       IS DISTINCT FROM
       ROW(OLD.fraud_evidence_status, OLD.fraud_verdict, OLD.fraud_rule_version,
           OLD.fraud_shadow_verdict, OLD.fraud_shadow_score, OLD.fraud_shadow_reasons,
           OLD.fraud_shadow_model_version, OLD.fraud_unavailable_cause) THEN
        IF OLD.fraud_evidence_status IS NOT NULL
           OR NOT (OLD.status = 'PENDING' AND NEW.status = 'APPROVED') THEN
            RAISE EXCEPTION 'payment proposal % fraud evidence is write-once at approval', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_payment_proposal_fraud_evidence_guard
    BEFORE UPDATE ON delegation_payment_proposals
    FOR EACH ROW EXECUTE FUNCTION payment_proposal_fraud_evidence_guard();
