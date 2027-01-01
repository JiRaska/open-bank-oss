-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- The release of a permitted legal debit that never booked needs two operators. They are compared by
-- the verified token `sub` as well as by username; these columns keep the `sub` next to each username.
--
-- NULL = nobody, or a step recorded before this migration (or by an older replica). Not backfilled: the
-- `sub` behind a stored username cannot be established afterwards. A request without one is never
-- approved; it is requested once more and void_superseded_requested_by keeps who asked first
-- and excludes that username from approving.
--
-- Rollback note: additive only. Return to the earlier image with
-- QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true (set in a rollout of its own before this migration
-- runs) and keep the columns, the check and this version of the trigger: it accepts the earlier
-- image's writes, and the values are evidence of who decided.
-- Locking: a catalogue change and one scan for the CHECK; lock_timeout bounds the wait.
SET LOCAL lock_timeout = '5s';

ALTER TABLE balance_legal_disbursement
    ADD COLUMN void_requested_by_sub VARCHAR(255),
    ADD COLUMN void_approved_by_sub VARCHAR(255),
    ADD COLUMN void_superseded_requested_by VARCHAR(255),
    -- A NULL side passes: the application refuses an unidentified operator, so that an older replica
    -- keeps working during the rollout.
    ADD CONSTRAINT balance_legal_disbursement_two_operator_sub CHECK (void_approved_by_sub <> void_requested_by_sub),
    ADD CONSTRAINT balance_legal_disbursement_superseded_requester CHECK (void_approved_by <> void_superseded_requested_by);

-- V18's guard with the new columns: the requester's subject is set together with the requester and then
-- frozen, and only a request without a subject can be replaced, by one that has it.
CREATE OR REPLACE FUNCTION guard_balance_legal_rows() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    -- What a step may change on a disbursement; everything else is fixed when the row is written.
    release_columns CONSTANT TEXT[] := ARRAY['status', 'updated_at', 'permit_expires_at', 'void_requested_by',
        'void_approved_by', 'void_requested_by_sub', 'void_approved_by_sub', 'void_superseded_requested_by'];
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
            -- PERMITTED changes only by the maker (sets void_requested_by once, and once more while
            -- the stored request has no subject; the earlier username is kept) or the checker
            -- (VOID with a different void_approved_by), after the permit window ended.
            OR (OLD.status = 'PERMITTED' AND NOT (
                (NEW.status = 'PERMITTED' AND NEW.void_requested_by IS NOT NULL AND NEW.void_approved_by IS NULL
                    AND NEW.void_approved_by_sub IS NULL
                    AND NEW.void_superseded_requested_by IS NOT DISTINCT FROM OLD.void_requested_by
                    AND (OLD.void_requested_by IS NULL
                        OR (OLD.void_requested_by_sub IS NULL AND NEW.void_requested_by_sub IS NOT NULL)))
                OR (NEW.status = 'VOID' AND OLD.void_requested_by IS NOT NULL
                    AND NEW.void_requested_by = OLD.void_requested_by AND NEW.void_approved_by IS NOT NULL
                    AND NEW.void_requested_by_sub IS NOT DISTINCT FROM OLD.void_requested_by_sub
                    AND NEW.void_superseded_requested_by IS NOT DISTINCT FROM OLD.void_superseded_requested_by)
            ) OR (OLD.status = 'PERMITTED' AND OLD.permit_expires_at >= now()))
            OR (OLD.status <> 'PERMITTED' AND num_nonnulls(NEW.void_requested_by, NEW.void_approved_by,
                NEW.void_requested_by_sub, NEW.void_approved_by_sub, NEW.void_superseded_requested_by) > 0)
            OR (NEW.status = 'VOID' AND OLD.status NOT IN ('RESERVING', 'HELD', 'PERMITTED'))
            OR (NEW.status = 'PERMITTED' AND NEW.permit_expires_at IS NULL)
            OR (OLD.permit_expires_at IS NOT NULL AND NEW.permit_expires_at IS DISTINCT FROM OLD.permit_expires_at)
            OR (to_jsonb(NEW) - release_columns) IS DISTINCT FROM (to_jsonb(OLD) - release_columns) THEN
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
