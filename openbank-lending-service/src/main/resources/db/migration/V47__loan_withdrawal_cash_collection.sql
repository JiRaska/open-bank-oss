-- SPDX-License-Identifier: Apache-2.0
-- A statutory withdrawal debits the disbursed cash back before it unwinds the loan (ADR-0215 D4).
--
-- loan_disbursement_receipt records that the borrower was actually paid: a loan row also exists when
-- the ledger booked a disbursement and the credit then failed, and such a borrower must not be debited.
-- The `loan.disbursed` outbox row is written only after the credit is confirmed. It is copied by trigger
-- so that the proof outlives outbox retention and covers pods of the previous version.
--
-- Rollback: revert the service and KEEP this schema. The previous version ignores all of it, but it
-- unwinds a withdrawal without collecting the cash, so finish or hold open withdrawals first.

CREATE TABLE loan_disbursement_receipt (
    loan_id      UUID        PRIMARY KEY REFERENCES loan (id) ON DELETE CASCADE,
    confirmed_at TIMESTAMPTZ NOT NULL
);

CREATE FUNCTION record_loan_disbursement_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO loan_disbursement_receipt (loan_id, confirmed_at)
        SELECT id, NEW.created_at FROM loan WHERE id = NEW.aggregate_id
        ON CONFLICT (loan_id) DO NOTHING;
    RETURN NEW;
END;
$$;
CREATE TRIGGER loan_disbursement_receipt_from_outbox AFTER INSERT ON lending_outbox
    FOR EACH ROW WHEN (NEW.event_type = 'loan.disbursed')
    EXECUTE FUNCTION record_loan_disbursement_receipt();

INSERT INTO loan_disbursement_receipt (loan_id, confirmed_at)
    SELECT l.id, min(o.created_at) FROM lending_outbox o JOIN loan l ON l.id = o.aggregate_id
    WHERE o.event_type = 'loan.disbursed' GROUP BY l.id
    ON CONFLICT (loan_id) DO NOTHING;

-- The account and a random reference part are bound before a debit request and kept until it is refused.
-- transaction-service answers a known key with whatever it stored under it, so a reference that could be
-- derived from the loan id would not prove that this debit was made.
ALTER TABLE loan_exit
    ADD COLUMN cash_debit_account_id UUID,
    ADD COLUMN cash_debit_nonce      UUID;

CREATE OR REPLACE FUNCTION refuse_loan_exit_rewrite() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    writable CONSTANT TEXT[] :=
        ARRAY['completed_at', 'next_recovery_at', 'cash_debit_account_id', 'cash_debit_nonce'];
BEGIN
    IF OLD.completed_at IS NOT NULL OR (to_jsonb(NEW) - writable) IS DISTINCT FROM (to_jsonb(OLD) - writable)
    THEN
        RAISE EXCEPTION 'A loan exit cannot be rewritten' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
