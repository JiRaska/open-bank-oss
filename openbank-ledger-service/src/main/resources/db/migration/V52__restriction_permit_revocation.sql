-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Revocation of an expired, unconsumed restriction permit (Balance's maker-checker release of a
-- legal debit that never booked). A revoked permit can never be claimed by the posting fence, and
-- a claimed one can never be revoked: the two transitions are mutually exclusive and one-way.
--
-- Rollback note: the column is evidence; to roll back, stop calling the revocation endpoint and
-- keep the column. Dropping it would make revoked permits claimable again, so it must not be
-- dropped while any row carries revoked_at.

ALTER TABLE ledger_restriction_permit ADD COLUMN revoked_at TIMESTAMPTZ;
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
