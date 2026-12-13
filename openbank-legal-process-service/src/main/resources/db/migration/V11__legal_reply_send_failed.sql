-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- A reply whose outbox row is parked FAILED gets its own terminal-until-acted-on state,
-- SEND_FAILED (#18747). Before this, such a reply stayed APPROVED forever: nothing retried it,
-- nothing said it would not leave, and nothing could re-arm it.
--
--   APPROVED    -> SEND_FAILED  only while the outbox row is FAILED (the sender sets it, after a
--                               final ISDS reconciliation found no accepted copy).
--   SEND_FAILED -> APPROVED     only while the outbox row is PENDING again (a supervisor requeue,
--                               with a reason, recorded in legal_reply_requeue).
--
-- SEND_FAILED is its own value and is never treated as sent: isds_message_id stays NULL.
--
-- Rollback: retain this schema and its evidence. Stop new settlement and check that
-- SELECT count(*) FROM legal_reply WHERE status = 'SEND_FAILED' returns zero before reverting
-- the application. Older versions cannot decode SEND_FAILED. If any remain, keep a compatible
-- version or roll forward. Requeue only with a supervisor decision to retry the actual notice.
-- Never delete legal_reply_requeue rows: they are evidence of who re-released a reply and why.

ALTER TABLE legal_reply DROP CONSTRAINT legal_reply_status_check;
ALTER TABLE legal_reply ADD CONSTRAINT legal_reply_status_check
    CHECK (status IN ('DRAFT', 'APPROVED', 'SENT', 'WITHDRAWN', 'SEND_FAILED'));
ALTER TABLE legal_reply ADD COLUMN send_failed_at TIMESTAMPTZ;
ALTER TABLE legal_reply ADD CONSTRAINT legal_reply_send_failed_at_check
    CHECK (status <> 'SEND_FAILED' OR send_failed_at IS NOT NULL);
ALTER TABLE legal_reply ADD CONSTRAINT legal_reply_send_failed_unsent_check
    CHECK (status <> 'SEND_FAILED' OR isds_message_id IS NULL);

DROP INDEX legal_reply_open_due;
CREATE INDEX legal_reply_open_due ON legal_reply (due_date) WHERE status IN ('DRAFT', 'APPROVED', 'SEND_FAILED');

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
        NEW.maker_subject, NEW.created_at)
       IS DISTINCT FROM
       (OLD.reply_id, OLD.receipt_id, OLD.legal_basis, OLD.disclosed_fields, OLD.restricted, OLD.recipient_box,
        OLD.recipient_source, OLD.override_reason, OLD.annotation, OLD.to_hands, OLD.recipient_ref_number,
        OLD.sender_ref_number, OLD.sender_ident, OLD.content_sha256, OLD.due_date, OLD.due_source,
        OLD.maker_subject, OLD.created_at) THEN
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

-- Who re-released a SEND_FAILED reply, and why. Append-only evidence.
CREATE TABLE legal_reply_requeue (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reply_id UUID NOT NULL REFERENCES legal_reply (reply_id),
    actor_subject VARCHAR(255) NOT NULL CHECK (actor_subject NOT LIKE 'service-account-%'),
    reason VARCHAR(500) NOT NULL CHECK (length(trim(reason)) > 0),
    reply_version INTEGER NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX legal_reply_requeue_reply ON legal_reply_requeue (reply_id, id);
CREATE TRIGGER legal_reply_requeue_append_only BEFORE UPDATE OR DELETE ON legal_reply_requeue
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_reply_requeue_no_truncate BEFORE TRUNCATE ON legal_reply_requeue
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();

ALTER TABLE legal_reply_audit DROP CONSTRAINT legal_reply_audit_action_check;
ALTER TABLE legal_reply_audit ADD CONSTRAINT legal_reply_audit_action_check
    CHECK (action IN ('CREATE', 'RECIPIENT_OVERRIDE', 'READ', 'READ_ATTACHMENT', 'APPROVE', 'WITHDRAW', 'SENT',
        'DELIVERY', 'SEND_FAILED', 'REQUEUE'));
