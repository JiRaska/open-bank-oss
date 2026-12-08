-- ADR-0400 D7: a payment originated by a connected MCP assistant's approved proposal carries an
-- agent-origin reference: channel, proposal id, MCP client id, and the mandate id + revision the
-- approval was checked against. References only - no payee, amount or reference is duplicated.
-- Asserted only by the verified customer-edge workload; immutable once written.
-- Rollback: stop the edge sending initiationOrigin, then drop the trigger, its function, the check
-- and the five columns in a forward migration. Nothing else reads them.
-- Locking: lock_timeout bounds the ACCESS EXCLUSIVE wait for the ADD COLUMNs (nullable, no default:
-- catalogue-only, no rewrite). The CHECK is added NOT VALID (no scan under ACCESS EXCLUSIVE) and
-- validated by V16 in its own transaction under SHARE UPDATE EXCLUSIVE.
SET LOCAL lock_timeout = '5s';

ALTER TABLE sepa_payments
    ADD COLUMN origin_channel VARCHAR(32),
    ADD COLUMN origin_proposal_id UUID,
    ADD COLUMN origin_mcp_client_id VARCHAR(255),
    ADD COLUMN origin_mandate_id UUID,
    ADD COLUMN origin_mandate_revision BIGINT;

ALTER TABLE sepa_payments
    ADD CONSTRAINT chk_sepa_payment_origin CHECK (
        (origin_channel IS NULL AND origin_proposal_id IS NULL AND origin_mcp_client_id IS NULL
            AND origin_mandate_id IS NULL AND origin_mandate_revision IS NULL)
        -- A CHECK accepts UNKNOWN, so a present origin must prove its channel explicitly.
        OR (origin_channel IS NOT DISTINCT FROM 'MCP_PROPOSAL' AND origin_proposal_id IS NOT NULL
            AND origin_mcp_client_id IS NOT NULL AND origin_mcp_client_id ~ '^[A-Za-z0-9._:-]{1,255}$'
            AND (origin_mandate_id IS NULL) = (origin_mandate_revision IS NULL)
            AND (origin_mandate_revision IS NULL OR origin_mandate_revision >= 0))
    ) NOT VALID;

CREATE FUNCTION sepa_payment_origin_guard() RETURNS trigger AS $$
BEGIN
    IF ROW(NEW.origin_channel, NEW.origin_proposal_id, NEW.origin_mcp_client_id, NEW.origin_mandate_id,
           NEW.origin_mandate_revision)
       IS DISTINCT FROM ROW(OLD.origin_channel, OLD.origin_proposal_id, OLD.origin_mcp_client_id,
           OLD.origin_mandate_id, OLD.origin_mandate_revision) THEN
        RAISE EXCEPTION 'payment initiation origin is immutable' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_sepa_payment_origin_guard
    BEFORE UPDATE ON sepa_payments
    FOR EACH ROW EXECUTE FUNCTION sepa_payment_origin_guard();
