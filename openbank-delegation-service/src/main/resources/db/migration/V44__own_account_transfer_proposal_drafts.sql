-- Add a separate, immutable instruction shape for internal transfer drafts.
-- Rollback: keep the additive schema and roll back application code only while no v2 rows exist.
-- Once v2 drafts can be created, keep a compatible reader and retain stored proposal evidence.

ALTER TABLE delegation_payment_proposals
    ADD COLUMN destination_account_id UUID,
    ALTER COLUMN creditor_iban DROP NOT NULL,
    ALTER COLUMN creditor_name DROP NOT NULL,
    DROP CONSTRAINT chk_payment_proposal_operation,
    ADD CONSTRAINT chk_payment_proposal_operation CHECK (
        (operation_type IN ('DOMESTIC_PAYMENT', 'SEPA_PAYMENT') AND destination_account_id IS NULL
            AND creditor_iban IS NOT NULL AND creditor_name IS NOT NULL)
        OR
        (operation_type = 'OWN_ACCOUNT_TRANSFER' AND destination_account_id IS NOT NULL
            AND destination_account_id <> debtor_account_id AND creditor_iban IS NULL AND creditor_name IS NULL
            AND reference IS NULL AND currency IN ('CZK', 'EUR') AND amount <= 1000000.00)
    );

CREATE OR REPLACE FUNCTION delegation_payment_proposal_guard() RETURNS trigger AS $$
BEGIN
    IF NEW.id <> OLD.id OR NEW.party_id <> OLD.party_id OR NEW.grant_id <> OLD.grant_id
        OR NEW.mcp_client_id <> OLD.mcp_client_id OR NEW.operation_type <> OLD.operation_type
        OR NEW.debtor_account_id <> OLD.debtor_account_id
        OR NEW.destination_account_id IS DISTINCT FROM OLD.destination_account_id
        OR NEW.creditor_iban IS DISTINCT FROM OLD.creditor_iban
        OR NEW.creditor_name IS DISTINCT FROM OLD.creditor_name OR NEW.amount <> OLD.amount
        OR NEW.currency <> OLD.currency OR NEW.reference IS DISTINCT FROM OLD.reference
        OR NEW.payload_sha256 <> OLD.payload_sha256 OR NEW.created_at <> OLD.created_at
        OR NEW.expires_at <> OLD.expires_at THEN
        RAISE EXCEPTION 'payment proposal % is immutable', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF NOT (
        (OLD.status = 'PENDING' AND NEW.status IN ('APPROVED', 'REJECTED', 'EXPIRED'))
        OR (OLD.status = 'APPROVED' AND NEW.status IN ('EXECUTED', 'EXECUTION_FAILED'))
    ) THEN
        RAISE EXCEPTION 'payment proposal % cannot move from % to %', OLD.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.revision <> OLD.revision + 1 THEN
        RAISE EXCEPTION 'payment proposal % revision must advance by one', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
