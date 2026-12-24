-- SPDX-License-Identifier: Apache-2.0
-- #20399: a settlement or withdrawal commits its amounts before the first ledger posting, and a retry
-- replays them. The ledger answers a repeated reference with the first journal and compares no amounts.
--
-- Rollback: finish every open row first (completed_at IS NULL), by repeating the settle or withdrawal
-- request. Then revert the service and KEEP this schema: the rows are the receipts of posted amounts. The
-- previous version ignores the table, and with no open row the triggers below do nothing. An open row left
-- behind keeps its loan frozen for that version too, because it can neither read nor complete it.
--
-- Rollout:
--   * A settlement or withdrawal that failed on the previous version may have posted its entries without a
--     row here. Before it is retried on this version, compare the amounts the ledger holds under
--     settle-<quote>-principal, settle-<quote>-compensation, withdraw-<loan> and withdraw-interest-<loan>
--     with what is owed: a repayment or a day in between makes them differ.
--   * Do not settle or withdraw while pods of the previous version run. The triggers stop such a pod from
--     storing a repayment before it debits, but a pod from before V39 debits first, and a write-off or
--     reschedule on an old pod may post before its change is refused here.

CREATE TABLE loan_exit (
    -- One per loan: an open exit is only ever finished, and a finished one has ended the loan.
    loan_id             UUID           PRIMARY KEY REFERENCES loan (id) ON DELETE CASCADE,
    kind                VARCHAR(16)    NOT NULL CHECK (kind IN ('SETTLEMENT', 'WITHDRAWAL')),
    settlement_quote_id UUID,
    currency            CHAR(3)        NOT NULL,
    principal_amount    NUMERIC(20, 2) NOT NULL CHECK (principal_amount >= 0),
    principal_reference VARCHAR(160)   NOT NULL UNIQUE,
    charge_amount       NUMERIC(20, 2) NOT NULL CHECK (charge_amount >= 0),
    charge_reference    VARCHAR(160)   NOT NULL UNIQUE,
    business_date       DATE           NOT NULL,
    requested_by        VARCHAR(255)   NOT NULL,
    requested_at        TIMESTAMPTZ    NOT NULL,
    synthetic           BOOLEAN        NOT NULL,
    next_recovery_at    TIMESTAMPTZ    NOT NULL,
    completed_at        TIMESTAMPTZ,
    CHECK ((kind = 'SETTLEMENT') = (settlement_quote_id IS NOT NULL))
);
CREATE INDEX idx_loan_exit_recovery ON loan_exit (next_recovery_at) WHERE completed_at IS NULL;

-- Only the outcome and the next recovery may be written later. Rows leave only with their loan (cascade).
CREATE FUNCTION refuse_loan_exit_rewrite() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.completed_at IS NOT NULL
        OR (to_jsonb(NEW) - 'completed_at' - 'next_recovery_at')
            IS DISTINCT FROM (to_jsonb(OLD) - 'completed_at' - 'next_recovery_at')
    THEN
        RAISE EXCEPTION 'A loan exit cannot be rewritten' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER loan_exit_append_only BEFORE UPDATE ON loan_exit
    FOR EACH ROW EXECUTE FUNCTION refuse_loan_exit_rewrite();

-- The service refuses these under the loan lock. The triggers hold for a pod that does not know the table.
CREATE FUNCTION refuse_change_during_loan_exit() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    changed_loan UUID;
BEGIN
    IF TG_TABLE_NAME = 'loan' THEN
        changed_loan := NEW.id;
    ELSE
        changed_loan := NEW.loan_id;
    END IF;
    IF EXISTS (SELECT 1 FROM loan_exit WHERE loan_id = changed_loan AND completed_at IS NULL) THEN
        RAISE EXCEPTION 'Loan % has an unfinished settlement or withdrawal', changed_loan USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER loan_frozen_during_exit BEFORE UPDATE ON loan
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status OR OLD.version IS DISTINCT FROM NEW.version)
    EXECUTE FUNCTION refuse_change_during_loan_exit();
CREATE TRIGGER loan_repayment_refused_during_exit BEFORE INSERT ON loan_repayment
    FOR EACH ROW EXECUTE FUNCTION refuse_change_during_loan_exit();
CREATE TRIGGER installment_frozen_during_exit BEFORE UPDATE ON installment
    FOR EACH ROW WHEN (OLD.paid IS DISTINCT FROM NEW.paid
        OR OLD.settled_principal IS DISTINCT FROM NEW.settled_principal
        OR OLD.settled_interest IS DISTINCT FROM NEW.settled_interest)
    EXECUTE FUNCTION refuse_change_during_loan_exit();
