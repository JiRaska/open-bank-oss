-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Two-person decisions compare the verified token `sub` of both people as well as their usernames.
-- These columns keep the `sub` next to the username, which stays for display and comparison.
--
-- NULL = recorded before this migration (or by an older replica). Not backfilled: the `sub` behind a
-- stored username cannot be established afterwards. The application refuses to complete a decision
-- on such a step. A triage may still be named by its triager_sub (V12), the same verified value for
-- people who hold intake directly. Ways on: withdraw and redraft the reply; triage the receipt again; propose the
-- next restriction revision.
--
-- Rollback: additive only. Return to the earlier image with
-- QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true and keep the columns, checks and functions: the
-- values are evidence of who decided, and earlier versions leave them NULL.
-- Locking: catalogue changes and one scan per table for the CHECKs; lock_timeout bounds the wait.
SET LOCAL lock_timeout = '5s';

ALTER TABLE legal_receipt_classification ADD COLUMN classified_by_sub VARCHAR(255);

ALTER TABLE legal_reply
    ADD COLUMN maker_sub VARCHAR(255),
    ADD COLUMN approver_sub VARCHAR(255),
    ADD CONSTRAINT legal_reply_two_person_sub CHECK (approver_sub <> maker_sub);

ALTER TABLE legal_restriction_revision
    ADD COLUMN proposed_by_sub VARCHAR(255),
    ADD COLUMN confirmed_by_sub VARCHAR(255),
    ADD CONSTRAINT legal_restriction_revision_two_person_sub CHECK (confirmed_by_sub <> proposed_by_sub);

-- As in V11, plus: maker_sub is frozen with the maker, approver_sub is set once with the approver.
CREATE OR REPLACE FUNCTION legal_reply_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    outbox_state VARCHAR(16);
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'legal_reply rows are never deleted';
    END IF;
    IF (NEW.reply_id, NEW.receipt_id, NEW.legal_basis, NEW.disclosed_fields, NEW.restricted, NEW.recipient_box,
        NEW.recipient_source, NEW.override_reason, NEW.annotation, NEW.to_hands, NEW.recipient_ref_number,
        NEW.sender_ref_number, NEW.sender_ident, NEW.content_sha256, NEW.due_date, NEW.due_source,
        NEW.maker_subject, NEW.maker_sub, NEW.created_at)
       IS DISTINCT FROM
       (OLD.reply_id, OLD.receipt_id, OLD.legal_basis, OLD.disclosed_fields, OLD.restricted, OLD.recipient_box,
        OLD.recipient_source, OLD.override_reason, OLD.annotation, OLD.to_hands, OLD.recipient_ref_number,
        OLD.sender_ref_number, OLD.sender_ident, OLD.content_sha256, OLD.due_date, OLD.due_source,
        OLD.maker_subject, OLD.maker_sub, OLD.created_at) THEN
        RAISE EXCEPTION 'legal_reply content is immutable';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status AND NOT (
        (OLD.status = 'DRAFT' AND NEW.status IN ('APPROVED', 'WITHDRAWN')) OR
        (OLD.status = 'APPROVED' AND NEW.status IN ('SENT', 'SEND_FAILED')) OR
        (OLD.status = 'SEND_FAILED' AND NEW.status = 'APPROVED')) THEN
        RAISE EXCEPTION 'legal_reply status cannot move from % to %', OLD.status, NEW.status;
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status AND (NEW.status = 'SEND_FAILED' OR OLD.status = 'SEND_FAILED') THEN
        SELECT state INTO outbox_state FROM legal_reply_outbox WHERE reply_id = NEW.reply_id;
        IF NEW.status = 'SEND_FAILED' AND outbox_state IS DISTINCT FROM 'FAILED' THEN
            RAISE EXCEPTION 'legal_reply can only become SEND_FAILED while its outbox row is FAILED';
        END IF;
        IF OLD.status = 'SEND_FAILED' AND outbox_state IS DISTINCT FROM 'PENDING' THEN
            RAISE EXCEPTION 'legal_reply can only be requeued once its outbox row is PENDING again';
        END IF;
    END IF;
    IF NEW.send_failed_at IS DISTINCT FROM OLD.send_failed_at
       AND NOT (OLD.status = 'APPROVED' AND NEW.status = 'SEND_FAILED') THEN
        RAISE EXCEPTION 'legal_reply failure timestamp only changes during settlement';
    END IF;
    IF (OLD.approver_subject IS NOT NULL AND NEW.approver_subject IS DISTINCT FROM OLD.approver_subject)
       OR (OLD.approver_subject IS NOT NULL AND NEW.approver_sub IS DISTINCT FROM OLD.approver_sub)
       OR (OLD.approved_at IS NOT NULL AND NEW.approved_at IS DISTINCT FROM OLD.approved_at)
       OR (OLD.isds_message_id IS NOT NULL AND NEW.isds_message_id IS DISTINCT FROM OLD.isds_message_id)
       OR (OLD.sent_at IS NOT NULL AND NEW.sent_at IS DISTINCT FROM OLD.sent_at)
       OR (OLD.signed_message_key IS NOT NULL AND NEW.signed_message_key IS DISTINCT FROM OLD.signed_message_key)
       OR (OLD.signed_message_sha256 IS NOT NULL AND NEW.signed_message_sha256 IS DISTINCT FROM OLD.signed_message_sha256)
       OR (OLD.withdrawn_by IS NOT NULL AND NEW.withdrawn_by IS DISTINCT FROM OLD.withdrawn_by)
       OR (OLD.delivery_final AND NOT NEW.delivery_final) THEN
        RAISE EXCEPTION 'legal_reply set-once column changed';
    END IF;
    RETURN NEW;
END;
$$;

-- As in V10, plus: proposed_by_sub is frozen with the proposer.
CREATE OR REPLACE FUNCTION legal_restriction_revision_guard() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'legal_restriction_revision is append-only';
    END IF;
    IF OLD.confirmed_by IS NOT NULL
        OR NEW.confirmed_by IS NULL
        OR (NEW.restriction_id, NEW.revision, NEW.instrument_revision, NEW.disposition, NEW.extent_type,
            NEW.extent_value, NEW.extent_currency, NEW.content_sha256, NEW.proposed_by, NEW.proposed_by_sub,
            NEW.proposed_at)
            IS DISTINCT FROM
           (OLD.restriction_id, OLD.revision, OLD.instrument_revision, OLD.disposition, OLD.extent_type,
            OLD.extent_value, OLD.extent_currency, OLD.content_sha256, OLD.proposed_by, OLD.proposed_by_sub,
            OLD.proposed_at) THEN
        RAISE EXCEPTION 'a restriction revision may only be confirmed, once, without changing its terms';
    END IF;
    RETURN NEW;
END;
$$;
