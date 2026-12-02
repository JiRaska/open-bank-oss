-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Ledger-local projection of shared account restrictions (openbank-libs-restriction) and the
-- posting fence that reads it. Enrolment happens ONLY through the restriction projection
-- endpoint; this migration enrolls nothing, so every existing account behaves as before.
--
-- Rollback note: tables are append-only evidence. To roll back, revert the application wiring
-- first and keep the rows. Removing the fence while any account is enrolled releases every
-- restricted balance, so suspend postings on enrolled accounts before doing so.

-- One row per enrolled account: its presence is what makes the fence take the lock path.
-- revision advances on EVERY restriction change of the account and invalidates open permits.
CREATE TABLE ledger_restriction_account (
    account_id UUID PRIMARY KEY,
    revision BIGINT NOT NULL CHECK (revision > 0),
    updated_at TIMESTAMPTZ NOT NULL
);

-- Complete snapshot per restriction. RELEASE rows are tombstones and are never deleted.
-- currency NULL = every currency pocket of the account (account scope).
CREATE TABLE ledger_restriction (
    restriction_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES ledger_restriction_account (account_id),
    currency CHAR(3) CHECK (currency ~ '^[A-Z]{3}$'),
    source VARCHAR(32) NOT NULL CHECK (source IN ('LEGAL', 'FRAUD', 'AML', 'OPERATOR', 'PARTY_STANDING')),
    -- Required exactly for LEGAL; the reason behind a restriction is NOT stored here (need-to-know,
    -- the legal-orders ADR (#17943)): it stays with the owning service behind its audited lookup.
    legal_kind VARCHAR(32) CHECK (legal_kind IN ('ENFORCEMENT', 'INSOLVENCY', 'ESTATE', 'CRIMINAL_SEIZURE')),
    -- Opaque Party representation reference (the insolvency ADR (#17938) D3); Party owns who may act.
    representation_ref UUID,
    revision BIGINT NOT NULL CHECK (revision > 0),
    disposition VARCHAR(16) NOT NULL CHECK (disposition IN ('PENDING', 'HOLD', 'RELEASE')),
    full_hold BOOLEAN NOT NULL,
    limited_amount NUMERIC(19, 4) CHECK (limited_amount > 0),
    protected_amount NUMERIC(19, 4) CHECK (protected_amount > 0),
    tipping_off VARCHAR(16) NOT NULL CHECK (tipping_off IN ('NONE', 'RESTRICTED')),
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    applied_at TIMESTAMPTZ NOT NULL,
    CHECK ((source = 'LEGAL') = (legal_kind IS NOT NULL)),
    CHECK (disposition = 'HOLD' OR (NOT full_hold AND limited_amount IS NULL AND protected_amount IS NULL)),
    CHECK (disposition <> 'HOLD' OR full_hold <> (limited_amount IS NOT NULL)),
    CHECK (currency IS NOT NULL OR (limited_amount IS NULL AND protected_amount IS NULL))
);

CREATE INDEX ledger_restriction_active ON ledger_restriction (account_id) WHERE disposition <> 'RELEASE';

-- A permit admits ONE debit above the debitable amount at ONE account revision (e.g. the payout
-- of garnished funds). Issued only in-process from verified legal review + a funded reservation.
CREATE TABLE ledger_restriction_permit (
    account_id UUID NOT NULL REFERENCES ledger_restriction_account (account_id),
    currency CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    transaction_id UUID NOT NULL,
    account_revision BIGINT NOT NULL CHECK (account_revision > 0),
    intent JSONB NOT NULL CHECK (jsonb_typeof(intent) = 'object'),
    is_reversal BOOLEAN GENERATED ALWAYS AS ((intent ->> 'reversal_of') IS NOT NULL) STORED,
    valid_until TIMESTAMPTZ NOT NULL,
    verification_ref UUID NOT NULL,
    reservation_ref UUID NOT NULL UNIQUE,
    verified_actor UUID NOT NULL,
    consumed_by UUID,
    PRIMARY KEY (account_id, currency, transaction_id, account_revision, is_reversal)
);

-- A transaction's forward leg and its reversal may each consume one permit per pocket, once.
CREATE UNIQUE INDEX ledger_restriction_permit_claim_once
    ON ledger_restriction_permit (account_id, currency, transaction_id, is_reversal)
    WHERE consumed_by IS NOT NULL;

-- Serialises every writer of one account's restriction state with every debit of it.
CREATE FUNCTION ledger_restriction_lock_key(account UUID)
RETURNS BIGINT LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT hashtextextended('ledger-restriction:' || account::text, 381)
$$;

CREATE FUNCTION guard_ledger_restriction_rows() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION '% rows are evidence and cannot be deleted', TG_TABLE_NAME USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF NEW.account_id IS DISTINCT FROM OLD.account_id OR NEW.revision <= OLD.revision THEN
            RAISE EXCEPTION '% revision must advance on the same account', TG_TABLE_NAME USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_restriction_account_guard
    BEFORE UPDATE OR DELETE ON ledger_restriction_account
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_restriction_rows();
CREATE TRIGGER ledger_restriction_guard
    BEFORE UPDATE OR DELETE ON ledger_restriction
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_restriction_rows();

-- Permits are evidence too: only the one-way claim (consumed_by NULL -> set) may change a row.
CREATE FUNCTION guard_ledger_restriction_permit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'ledger_restriction_permit rows are evidence and cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF OLD.consumed_by IS NOT NULL OR NEW.consumed_by IS NULL
        -- is_reversal is a STORED generated column: NEW carries it only after BEFORE triggers run,
        -- so compare everything else (it derives from intent, which IS compared).
        OR (to_jsonb(NEW) - 'consumed_by' - 'is_reversal') IS DISTINCT FROM (to_jsonb(OLD) - 'consumed_by' - 'is_reversal') THEN
        RAISE EXCEPTION 'a permit may only be claimed once and is otherwise immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_restriction_permit_guard
    BEFORE UPDATE OR DELETE ON ledger_restriction_permit
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_restriction_permit();
