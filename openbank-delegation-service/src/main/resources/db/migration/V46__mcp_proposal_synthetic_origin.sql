-- ADR-0252: persist the authenticated creation taint across later mobile decisions and background expiry.
-- Historical proposals carry no authenticated evidence and therefore default to real.
-- Rollback: stop writers of this column, then drop the trigger, function and column in a forward migration.
ALTER TABLE delegation_payment_proposals ADD COLUMN synthetic BOOLEAN NOT NULL DEFAULT FALSE;

CREATE FUNCTION delegation_payment_proposal_origin_guard() RETURNS trigger AS $$
BEGIN
    IF NEW.synthetic IS DISTINCT FROM OLD.synthetic THEN
        RAISE EXCEPTION 'payment proposal origin is immutable' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_payment_proposal_origin_guard
    BEFORE UPDATE OF synthetic ON delegation_payment_proposals
    FOR EACH ROW EXECUTE FUNCTION delegation_payment_proposal_origin_guard();
