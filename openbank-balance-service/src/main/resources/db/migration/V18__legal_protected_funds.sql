-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Protected (unseizable) funds and creditor remittance for attached accounts (ADR-0395, ADR-0397;
-- CZ o.s.r. ss.304b, 307, 309). Balance owns the amounts; the ledger only checks posting permits.
-- Nothing here is populated by this migration, so every existing account behaves as before.
--
-- Rollback note: rows are evidence of what was paid out under a court order and are never deleted.
-- To roll back, remove the application wiring first (no new rows), keep the tables, and only then
-- drop them in a later migration once retention allows:
--   DROP TABLE balance_legal_disbursement; DROP TABLE balance_legal_attached_account;
--   DROP TABLE balance_legal_proceedings; DROP TABLE balance_protected_allowance;
-- While the ledger's legal enforcement flag is ON, removing this service's permit issuance stops
-- every debit from an attached account, protected funds included: switch the flag off first.

-- One-off protected amount per debtor (s.304b(2): overlapping proceedings share one allowance).
CREATE TABLE balance_protected_allowance (
    allowance_id     UUID PRIMARY KEY,
    debtor_party_id  UUID           NOT NULL,
    currency         CHAR(3)        NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount           NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    -- s.304b(1) sentence 2: chosen once, on first use; never changes afterwards.
    account_id       UUID,
    -- The pack date the amount was read at (the delivery day of the first order).
    parameter_date   DATE           NOT NULL,
    -- TRUE when no verified pack period covered parameter_date and the nearest verified value was
    -- applied (the debtor keeps protection; an operator must verify the pack).
    parameter_provisional BOOLEAN   NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMPTZ    NOT NULL DEFAULT now()
);

CREATE INDEX balance_protected_allowance_debtor ON balance_protected_allowance (debtor_party_id);

CREATE TABLE balance_legal_proceedings (
    proceedings_id        UUID PRIMARY KEY,
    debtor_party_id       UUID           NOT NULL,
    currency              CHAR(3)        NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    -- s.309(2): rank is the delivery day; same-day orders share pro rata.
    delivered_on          DATE           NOT NULL,
    claim_amount          NUMERIC(19, 4) NOT NULL CHECK (claim_amount > 0),
    claim_due_on          DATE,
    -- s.307(2): remittance starts the day after this notice arrives (or after maturity).
    legal_force_notice_on DATE,
    -- The only account a remittance may credit (an internal account id); NULL = none recorded yet.
    creditor_account_id   UUID,
    ended                 BOOLEAN        NOT NULL DEFAULT FALSE,
    allowance_id          UUID           NOT NULL REFERENCES balance_protected_allowance (allowance_id),
    revision              BIGINT         NOT NULL CHECK (revision > 0),
    updated_at            TIMESTAMPTZ    NOT NULL DEFAULT now()
);

CREATE INDEX balance_legal_proceedings_allowance ON balance_legal_proceedings (allowance_id);

CREATE TABLE balance_legal_attached_account (
    proceedings_id UUID    NOT NULL REFERENCES balance_legal_proceedings (proceedings_id),
    account_id     UUID    NOT NULL,
    currency       CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    PRIMARY KEY (proceedings_id, account_id, currency)
);

CREATE INDEX balance_legal_attached_pocket ON balance_legal_attached_account (account_id, currency);

-- One authorised debit from an attached pocket: a debtor withdrawal or a creditor remittance.
-- RESERVING = authorised, hold not placed yet (counted explicitly); HELD = hold placed, no permit
-- yet; PERMITTED = the ledger issued the permit; VOID = the ledger definitively refused the
-- FIRST permit request of this disbursement (so no permit can exist), or two different operators
-- released a PERMITTED one after the ledger confirmed its permit EXPIRED_UNCONSUMED. Nothing else
-- releases a PERMITTED amount: an expired-unbooked permit is reported, never auto-released.
CREATE TABLE balance_legal_disbursement (
    transaction_id   UUID PRIMARY KEY,
    kind             VARCHAR(16)    NOT NULL CHECK (kind IN ('DEBTOR', 'REMITTANCE')),
    account_id       UUID           NOT NULL,
    currency         CHAR(3)        NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    amount           NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    allowance_id     UUID REFERENCES balance_protected_allowance (allowance_id),
    from_allowance   NUMERIC(19, 4) NOT NULL DEFAULT 0 CHECK (from_allowance >= 0 AND from_allowance <= amount),
    proceedings_id   UUID REFERENCES balance_legal_proceedings (proceedings_id),
    reservation_ref  UUID           NOT NULL UNIQUE,
    -- A replay of the transactionId must match ALL of: pocket, amount, kind, proceedings, posting, actor.
    posting_sha256   CHAR(64)       NOT NULL CHECK (posting_sha256 ~ '^[0-9a-f]{64}$'),
    actor            VARCHAR(255)   NOT NULL,
    status           VARCHAR(16)    NOT NULL CHECK (status IN ('RESERVING', 'HELD', 'PERMITTED', 'VOID')),
    -- The canonical posting the digest is computed over (evidence; what the permit was bound to).
    posting_canonical TEXT          NOT NULL,
    -- Set once, when the ledger issued the permit; the posting cannot book after it.
    permit_expires_at TIMESTAMPTZ,
    -- Maker-checker release of a PERMITTED-but-never-booked debit (ledger confirmed the permit
    -- EXPIRED_UNCONSUMED): two different operators, recorded for ever.
    void_requested_by VARCHAR(255),
    void_approved_by  VARCHAR(255),
    CHECK (void_approved_by IS NULL OR (void_requested_by IS NOT NULL AND void_approved_by <> void_requested_by)),
    created_at       TIMESTAMPTZ    NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CHECK ((kind = 'REMITTANCE') = (proceedings_id IS NOT NULL)),
    CHECK (kind = 'DEBTOR' OR from_allowance = 0)
);

CREATE INDEX balance_legal_disbursement_pocket ON balance_legal_disbursement (account_id, currency) WHERE status <> 'VOID';
CREATE INDEX balance_legal_disbursement_proceedings ON balance_legal_disbursement (proceedings_id) WHERE status <> 'VOID';
CREATE INDEX balance_legal_disbursement_allowance ON balance_legal_disbursement (allowance_id) WHERE status <> 'VOID';

-- Evidence: nothing is deleted, an allowance's account is set once, a disbursement only moves
-- RESERVING -> HELD -> PERMITTED, RESERVING | HELD -> VOID, PERMITTED -> VOID only by maker-checker; VOID is final.
CREATE FUNCTION guard_balance_legal_rows() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% rows are evidence and cannot be deleted', TG_TABLE_NAME USING ERRCODE = '23514';
    END IF;
    IF TG_TABLE_NAME = 'balance_protected_allowance' THEN
        -- Two one-way changes: the account is set once; a provisional amount is settled once, and
        -- only upwards (protection already granted is never taken back).
        IF (OLD.account_id IS NOT NULL AND NEW.account_id IS DISTINCT FROM OLD.account_id)
            OR (NEW.amount <> OLD.amount AND NOT (OLD.parameter_provisional AND NEW.amount > OLD.amount))
            OR (NEW.parameter_provisional AND NOT OLD.parameter_provisional)
            OR (to_jsonb(NEW) - 'account_id' - 'amount' - 'parameter_provisional')
                IS DISTINCT FROM (to_jsonb(OLD) - 'account_id' - 'amount' - 'parameter_provisional') THEN
            RAISE EXCEPTION 'a protected allowance only gains its account once and settles a provisional amount upwards'
                USING ERRCODE = '23514';
        END IF;
    ELSIF TG_TABLE_NAME = 'balance_legal_disbursement' THEN
        IF OLD.status = 'VOID' OR NEW.status = 'RESERVING'
            -- PERMITTED changes only by the maker (sets void_requested_by once) or the checker
            -- (VOID with a different void_approved_by), after the permit window ended.
            OR (OLD.status = 'PERMITTED' AND NOT (
                (NEW.status = 'PERMITTED' AND OLD.void_requested_by IS NULL AND NEW.void_requested_by IS NOT NULL
                    AND NEW.void_approved_by IS NULL)
                OR (NEW.status = 'VOID' AND OLD.void_requested_by IS NOT NULL
                    AND NEW.void_requested_by = OLD.void_requested_by AND NEW.void_approved_by IS NOT NULL)
            ) OR (OLD.status = 'PERMITTED' AND OLD.permit_expires_at >= now()))
            OR (OLD.status <> 'PERMITTED' AND (NEW.void_requested_by IS NOT NULL OR NEW.void_approved_by IS NOT NULL))
            OR (NEW.status = 'VOID' AND OLD.status NOT IN ('RESERVING', 'HELD', 'PERMITTED'))
            OR (NEW.status = 'PERMITTED' AND NEW.permit_expires_at IS NULL)
            OR (OLD.permit_expires_at IS NOT NULL AND NEW.permit_expires_at IS DISTINCT FROM OLD.permit_expires_at)
            OR (to_jsonb(NEW) - 'status' - 'updated_at' - 'permit_expires_at' - 'void_requested_by' - 'void_approved_by')
                IS DISTINCT FROM (to_jsonb(OLD) - 'status' - 'updated_at' - 'permit_expires_at' - 'void_requested_by'
                    - 'void_approved_by') THEN
            RAISE EXCEPTION 'a disbursement only advances its status' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_TABLE_NAME = 'balance_legal_proceedings' THEN
        IF NEW.revision <= OLD.revision OR NEW.debtor_party_id <> OLD.debtor_party_id OR NEW.currency <> OLD.currency
            OR NEW.delivered_on <> OLD.delivered_on OR NEW.allowance_id <> OLD.allowance_id
            OR (OLD.creditor_account_id IS NOT NULL AND NEW.creditor_account_id IS DISTINCT FROM OLD.creditor_account_id) OR (OLD.ended AND NOT NEW.ended) THEN
            RAISE EXCEPTION 'proceedings change only by a newer revision of their mutable terms' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER balance_protected_allowance_guard BEFORE UPDATE OR DELETE ON balance_protected_allowance
    FOR EACH ROW EXECUTE FUNCTION guard_balance_legal_rows();
CREATE TRIGGER balance_legal_proceedings_guard BEFORE UPDATE OR DELETE ON balance_legal_proceedings
    FOR EACH ROW EXECUTE FUNCTION guard_balance_legal_rows();
CREATE TRIGGER balance_legal_attached_account_guard BEFORE UPDATE OR DELETE ON balance_legal_attached_account
    FOR EACH ROW EXECUTE FUNCTION guard_balance_legal_rows();
CREATE TRIGGER balance_legal_disbursement_guard BEFORE UPDATE OR DELETE ON balance_legal_disbursement
    FOR EACH ROW EXECUTE FUNCTION guard_balance_legal_rows();

-- One active debtor per attached pocket (joint accounts are not offered). The application
-- serialises attachments per pocket; this trigger is the storage backstop.
CREATE FUNCTION guard_balance_legal_one_debtor() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM balance_legal_attached_account a
        JOIN balance_legal_proceedings p ON p.proceedings_id = a.proceedings_id
        JOIN balance_legal_proceedings mine ON mine.proceedings_id = NEW.proceedings_id
        WHERE a.account_id = NEW.account_id AND a.currency = NEW.currency AND NOT p.ended
          AND p.debtor_party_id <> mine.debtor_party_id) THEN
        RAISE EXCEPTION 'pocket % is attached for another debtor', NEW.account_id USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER balance_legal_attached_one_debtor BEFORE INSERT ON balance_legal_attached_account
    FOR EACH ROW EXECUTE FUNCTION guard_balance_legal_one_debtor();

GRANT ALL ON balance_protected_allowance, balance_legal_proceedings, balance_legal_attached_account,
    balance_legal_disbursement TO openbank;
