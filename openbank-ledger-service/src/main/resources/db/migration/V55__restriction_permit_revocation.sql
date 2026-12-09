-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Revocation of an expired, unconsumed restriction permit (Balance's maker-checker release of a
-- legal debit that never booked). A revoked permit can never be claimed by the posting fence, and
-- a claimed one can never be revoked: the two transitions are mutually exclusive and one-way.
--
-- Rollback: stop calling the revocation endpoint, keep the revocation-aware posting fence, and
-- retain the column and tombstone table as evidence. A pre-V55 application fence does not read
-- the tombstones and is NOT a supported rollback target once any tombstone exists. Dropping either
-- schema object would likewise let a released debit book again, so neither may be dropped while
-- it holds rows. A full application rollback with tombstones requires a separately reviewed
-- database-enforced compatibility control; merely reverting the application wiring is unsafe.

CREATE FUNCTION guard_ledger_restriction_revocation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger_restriction_revocation rows are evidence and cannot change' USING ERRCODE = '23514';
END;
$$;

ALTER TABLE ledger_restriction_permit ADD COLUMN revoked_at TIMESTAMPTZ;

-- Tombstone of every released legal debit, enrolled account or not: the fence refuses any later
-- posting of the transaction on the pocket (one primary-key lookup per debited pocket). No FK to
-- ledger_restriction_account on purpose: a never-enrolled account has no row there.
CREATE TABLE ledger_restriction_revocation (
    account_id     UUID        NOT NULL,
    currency       CHAR(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    transaction_id UUID        NOT NULL,
    outcome        VARCHAR(16) NOT NULL CHECK (outcome IN ('REVOKED', 'NONE')),
    revoked_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, currency, transaction_id)
);

CREATE TRIGGER ledger_restriction_revocation_guard
    BEFORE UPDATE OR DELETE ON ledger_restriction_revocation
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_restriction_revocation();
ALTER TABLE ledger_restriction_permit
    ADD CONSTRAINT ledger_restriction_permit_claim_xor_revoke CHECK (consumed_by IS NULL OR revoked_at IS NULL);

CREATE OR REPLACE FUNCTION guard_ledger_restriction_permit() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'ledger_restriction_permit rows are evidence and cannot be deleted' USING ERRCODE = '23514';
    END IF;
    -- Exactly one one-way transition from an open permit: claim (consumed_by) or revoke (revoked_at).
    IF OLD.consumed_by IS NOT NULL OR OLD.revoked_at IS NOT NULL
        OR (NEW.consumed_by IS NULL) = (NEW.revoked_at IS NULL)
        OR (to_jsonb(NEW) - 'consumed_by' - 'revoked_at' - 'is_reversal')
            IS DISTINCT FROM (to_jsonb(OLD) - 'consumed_by' - 'revoked_at' - 'is_reversal') THEN
        RAISE EXCEPTION 'a permit may only be claimed or revoked once and is otherwise immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
