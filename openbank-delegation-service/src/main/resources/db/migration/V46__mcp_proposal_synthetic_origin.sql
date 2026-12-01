-- ADR-0252/0331: retain the bank-app selection origin across proposal creation and later customer decisions.
-- Historical selections and proposals have no authenticated origin and retain NULL.
-- Rollback: stop new writers, then drop both origin triggers, their function and both columns in a forward migration.
ALTER TABLE mcp_connect_selected_accounts ADD COLUMN synthetic BOOLEAN;
ALTER TABLE delegation_payment_proposals ADD COLUMN synthetic BOOLEAN;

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

CREATE TRIGGER trg_mcp_selected_account_origin_guard
    BEFORE UPDATE OF synthetic ON mcp_connect_selected_accounts
    FOR EACH ROW EXECUTE FUNCTION delegation_payment_proposal_origin_guard();
