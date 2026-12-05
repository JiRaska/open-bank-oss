-- ADR-0400 D7: the spending-mandate id + revision an approval was checked against, written in the
-- approval's own transaction, so an approval retry answers with the same evidence the first answer
-- carried and a retried payment is stamped identically. Both NULL when no mandate bound it.
-- Nullable, no default: catalogue-only, no table rewrite; lock_timeout bounds the ACCESS EXCLUSIVE wait.
-- Rollback: FIRST roll the service image back to a pre-V61 build (this build's entity maps both
-- columns, and its select * entity reads fail once they are gone), THEN a forward migration drops the
-- trigger, its function and the two columns. The pre-V61 approve path reports no revision on retry.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delegation_payment_proposals
    ADD COLUMN checked_mandate_id UUID,
    ADD COLUMN checked_mandate_revision BIGINT;

-- Approval evidence is write-once: set only by the PENDING -> APPROVED transition, never changed
-- or cleared afterwards (the same shape as the payment rails' origin guard).
CREATE FUNCTION payment_proposal_checked_mandate_guard() RETURNS trigger AS $$
BEGIN
    IF ROW(NEW.checked_mandate_id, NEW.checked_mandate_revision)
       IS DISTINCT FROM ROW(OLD.checked_mandate_id, OLD.checked_mandate_revision) THEN
        IF OLD.checked_mandate_id IS NOT NULL OR OLD.checked_mandate_revision IS NOT NULL
           OR NOT (OLD.status = 'PENDING' AND NEW.status = 'APPROVED') THEN
            RAISE EXCEPTION 'payment proposal % checked mandate is write-once at approval', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_payment_proposal_checked_mandate_guard
    BEFORE UPDATE ON delegation_payment_proposals
    FOR EACH ROW EXECUTE FUNCTION payment_proposal_checked_mandate_guard();
