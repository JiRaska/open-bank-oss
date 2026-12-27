-- SPDX-License-Identifier: Apache-2.0
-- ADR-0264 phase D: a repayment is an amount split over what is due, in the order the loan pinned.
--
-- Rollback: revert the service and KEEP this schema. The previous version ignores the new columns and
-- tables, and the trigger below keeps settled amounts right for the rows it marks paid. Two limits:
--   * finish every PENDING loan_repayment first: only this version can replay one, and its debit may
--     already have happened;
--   * do not run the previous version while a partly settled installment exists. It would charge the
--     whole installment again. The trigger refuses that write, but only after the borrower was debited.
-- Dropping the tables would destroy the receipts of money already taken; that needs its own plan.
--
-- Rollout:
--   * Do not use POST /loans/{id}/repayments until no pod of the previous version is left. Such a pod does
--     not know partial settlement: asked to repay the installment, it debits all of it a second time.
--   * Finish installment repayments the previous version left half done (debited or partly posted, not yet
--     marked paid) first. It could book interest that was not accrued as INTEREST income; this version then
--     accrues the same interest, and the income is recognized twice.
--   * The ALTER TABLE statements lock installment exclusively, and the lock is held while every paid row is
--     updated: loan reads and writes that need the table wait for the whole migration.

-- NULL = no order pinned; the service then uses FEES,PENALTY,INTEREST,PRINCIPAL. Not backfilled: the
-- order of an existing loan's revision was never recorded, and reading today's catalog would invent it.
ALTER TABLE loan_application ADD COLUMN catalog_allocation_order VARCHAR(64);
ALTER TABLE loan ADD COLUMN allocation_order VARCHAR(64);

ALTER TABLE installment
    ADD COLUMN settled_principal NUMERIC(20, 2) NOT NULL DEFAULT 0,
    ADD COLUMN settled_interest  NUMERIC(20, 2) NOT NULL DEFAULT 0;

UPDATE installment SET settled_principal = principal, settled_interest = interest WHERE paid;

ALTER TABLE installment
    ADD CONSTRAINT chk_installment_settled_principal
        CHECK (settled_principal >= 0 AND settled_principal <= principal),
    ADD CONSTRAINT chk_installment_settled_interest
        CHECK (settled_interest >= 0 AND settled_interest <= interest);

-- "Paid" means both parts are settled. During a rolling deploy the previous version still marks rows
-- paid without knowing the settled columns: an untouched row is completed for it, a partly settled one
-- is refused, because that version charged the full installment and not the remainder.
CREATE FUNCTION installment_paid_means_settled() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.paid THEN
        IF NEW.settled_principal = 0 AND NEW.settled_interest = 0 THEN
            NEW.settled_principal := NEW.principal;
            NEW.settled_interest := NEW.interest;
        ELSIF NEW.settled_principal <> NEW.principal OR NEW.settled_interest <> NEW.interest THEN
            RAISE EXCEPTION 'A partly settled installment cannot be marked paid' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER installment_paid_means_settled BEFORE INSERT OR UPDATE ON installment
    FOR EACH ROW EXECUTE FUNCTION installment_paid_means_settled();

-- An accrual whose day closed before the ledger answered is moved to the open day. This keeps the day it was
-- first sent for, because a request for that day may still prove to be the one the ledger booked.
ALTER TABLE lending_accrual_progress
    ADD COLUMN first_requested_date DATE,
    ADD CONSTRAINT chk_accrual_redated_forward
        CHECK (first_requested_date IS NULL OR first_requested_date <= requested_date);

-- Interest repaid before a settlement quote is credit against its interest only, never against principal.
ALTER TABLE settlement_quote ADD COLUMN unapplied_credit_interest NUMERIC(20, 2) NOT NULL DEFAULT 0;

-- The committed intent of a repayment, and afterwards its receipt. No free text from the caller.
CREATE TABLE loan_repayment (
    id                    UUID           PRIMARY KEY,
    loan_id               UUID           NOT NULL REFERENCES loan (id) ON DELETE CASCADE,
    source                VARCHAR(16)    NOT NULL CHECK (source IN ('AMOUNT', 'INSTALLMENT')),
    idempotency_key       VARCHAR(255)   NOT NULL,
    target_installment_id UUID,
    amount                NUMERIC(20, 2) NOT NULL CHECK (amount >= 0),
    currency              CHAR(3)        NOT NULL,
    allocation_order      VARCHAR(64)    NOT NULL,
    debit_reference       VARCHAR(160)   NOT NULL UNIQUE,
    business_date         DATE           NOT NULL,
    requested_by          VARCHAR(255)   NOT NULL,
    requested_at          TIMESTAMPTZ    NOT NULL,
    status                VARCHAR(16)    NOT NULL CHECK (status IN ('PENDING', 'COMPLETED', 'REFUSED')),
    -- Raised and committed before every debit request, so a rejection can be told from the answer to a
    -- request that was not the only one sent.
    debit_attempts        INTEGER        NOT NULL DEFAULT 0 CHECK (debit_attempts >= 0),
    debit_account_id      UUID,
    debit_confirmed_at    TIMESTAMPTZ,
    synthetic             BOOLEAN        NOT NULL,
    next_recovery_at      TIMESTAMPTZ    NOT NULL,
    finished_at           TIMESTAMPTZ,
    refusal_code          VARCHAR(64),
    refusal_reason        VARCHAR(512),
    UNIQUE (loan_id, source, idempotency_key),
    CHECK (source = 'INSTALLMENT' OR amount > 0),
    CHECK ((source = 'INSTALLMENT') = (target_installment_id IS NOT NULL)),
    CHECK ((status = 'PENDING') = (finished_at IS NULL)),
    CHECK ((status = 'REFUSED') = (refusal_code IS NOT NULL)),
    -- Once the borrower was debited the only way is forward.
    CHECK (status <> 'REFUSED' OR debit_confirmed_at IS NULL),
    CHECK (debit_attempts = 0 OR debit_account_id IS NOT NULL)
);

-- One repayment of a loan at a time: a second one must not be split over amounts the first has claimed.
CREATE UNIQUE INDEX uq_loan_repayment_pending ON loan_repayment (loan_id) WHERE status = 'PENDING';
CREATE INDEX idx_loan_repayment_recovery ON loan_repayment (next_recovery_at) WHERE status = 'PENDING';

-- installment_id has no foreign key: a reschedule deletes untouched unpaid installments, and a refused
-- repayment may name one of them.
CREATE TABLE loan_repayment_allocation (
    repayment_id       UUID           NOT NULL REFERENCES loan_repayment (id) ON DELETE CASCADE,
    line_number        INTEGER        NOT NULL,
    installment_id     UUID           NOT NULL,
    installment_number INTEGER        NOT NULL,
    component          VARCHAR(16)    NOT NULL CHECK (component IN ('FEES', 'PENALTY', 'INTEREST', 'PRINCIPAL')),
    amount             NUMERIC(20, 2) NOT NULL CHECK (amount > 0),
    posting_reference  VARCHAR(160)   NOT NULL,
    PRIMARY KEY (repayment_id, line_number),
    UNIQUE (repayment_id, posting_reference)
);
CREATE INDEX idx_loan_repayment_allocation_installment ON loan_repayment_allocation (installment_id);

-- Append-only: what was asked for and how it was split never changes, and a finished receipt is final.
-- Rows leave only with their loan (cascade).
CREATE FUNCTION refuse_loan_repayment_rewrite() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'PENDING'
        OR (OLD.debit_account_id IS NOT NULL AND NEW.debit_account_id IS DISTINCT FROM OLD.debit_account_id)
        OR (NEW.id, NEW.loan_id, NEW.source, NEW.idempotency_key, NEW.amount, NEW.currency,
            NEW.allocation_order, NEW.debit_reference, NEW.business_date, NEW.requested_by, NEW.requested_at)
            IS DISTINCT FROM
           (OLD.id, OLD.loan_id, OLD.source, OLD.idempotency_key, OLD.amount, OLD.currency,
            OLD.allocation_order, OLD.debit_reference, OLD.business_date, OLD.requested_by, OLD.requested_at)
        OR NEW.target_installment_id IS DISTINCT FROM OLD.target_installment_id
        OR NEW.synthetic <> OLD.synthetic
        OR NEW.debit_attempts < OLD.debit_attempts
        OR (OLD.debit_confirmed_at IS NOT NULL AND NEW.debit_confirmed_at IS DISTINCT FROM OLD.debit_confirmed_at)
    THEN
        RAISE EXCEPTION 'A loan repayment receipt cannot be rewritten' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER loan_repayment_append_only BEFORE UPDATE ON loan_repayment
    FOR EACH ROW EXECUTE FUNCTION refuse_loan_repayment_rewrite();

CREATE FUNCTION refuse_loan_repayment_allocation_rewrite() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'A loan repayment allocation cannot be rewritten' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER loan_repayment_allocation_append_only BEFORE UPDATE ON loan_repayment_allocation
    FOR EACH ROW EXECUTE FUNCTION refuse_loan_repayment_allocation_rewrite();

-- A backfill void offsets a loan's ledger legs over several remote calls, during which no database lock
-- can be held. This row is committed under the loan lock before the first of them; while the loan is
-- marked, no repayment or other servicing posting starts. It stays: a half-offset loan must be voided
-- to the end, and a voided one never returns to the book.
CREATE TABLE loan_ledger_void (
    loan_id         UUID        PRIMARY KEY REFERENCES loan (id) ON DELETE CASCADE,
    void_request_id UUID        NOT NULL,
    started_at      TIMESTAMPTZ NOT NULL
);
