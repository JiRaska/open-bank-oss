-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Statutory court notifications for Czech protected accounts (o.s.ř. §304c(1), #18099).
--
-- account-service publishes ProtectedAccountEstablished and ProtectedAccountDuplicateDetected.
-- Each event becomes one TRIGGER row (keyed by the producer's event id, so a redelivered record is
-- a no-op) and one OBLIGATION per court whose verified, attested court notice names the debtor.
-- An obligation is discharged only by a reply drafted, four-eyes approved and sent over the
-- existing reply machinery (V6) whose ISDS delivery is ACCEPTED or FICTION. The recipient is
-- pinned from the verified court notice's envelope by that machinery, never typed.
--
-- Rollback: additive only. Disable the consumer channel, stop the court-notification API, then
-- revert the writer. Every table below is legal evidence: never drop, update or truncate it to
-- "fix" a row; a wrong notification is corrected by withdrawing its draft and drafting again.

CREATE TABLE legal_court_notification_trigger (
    event_id UUID PRIMARY KEY,
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('ESTABLISHED', 'DUPLICATE')),
    request_id UUID NOT NULL,
    party_id UUID NOT NULL,
    account_id UUID NOT NULL,
    other_account_id UUID,
    due_date DATE NOT NULL,
    court_count INTEGER NOT NULL CHECK (court_count >= 0),
    synthetic BOOLEAN NOT NULL DEFAULT false,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((kind = 'DUPLICATE') = (other_account_id IS NOT NULL)),
    -- One obligation set per request, kind and (for a duplicate) the other protected account,
    -- whatever event id a republish carries. A second, different duplicate is a new duty.
    UNIQUE NULLS NOT DISTINCT (request_id, kind, other_account_id)
);

CREATE TABLE legal_court_notification (
    notification_id UUID PRIMARY KEY,
    event_id UUID NOT NULL REFERENCES legal_court_notification_trigger (event_id),
    -- The court notice whose VERIFIED envelope pins the court's data box. NULL = "courts unknown":
    -- no verified, attested court notice matched the debtor. That placeholder is a durable open
    -- duty for manual resolution, re-matched by the sweep and resolved (resolved_at) once a court
    -- notice for the debtor is attested.
    receipt_id UUID REFERENCES legal_delivery_inbox (receipt_id),
    due_date DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    escalated_at TIMESTAMPTZ,
    resolved_at TIMESTAMPTZ,
    CHECK (resolved_at IS NULL OR receipt_id IS NULL),
    UNIQUE (event_id, receipt_id)
);
CREATE UNIQUE INDEX legal_court_notification_one_unmatched ON legal_court_notification (event_id)
    WHERE receipt_id IS NULL;
CREATE INDEX legal_court_notification_due ON legal_court_notification (due_date) WHERE escalated_at IS NULL;

-- Content is frozen; escalated_at and resolved_at are set once.
CREATE FUNCTION legal_court_notification_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'legal_court_notification rows are never deleted';
    END IF;
    IF (NEW.notification_id, NEW.event_id, NEW.receipt_id, NEW.due_date, NEW.created_at)
       IS DISTINCT FROM (OLD.notification_id, OLD.event_id, OLD.receipt_id, OLD.due_date, OLD.created_at)
       OR (OLD.escalated_at IS NOT NULL AND NEW.escalated_at IS DISTINCT FROM OLD.escalated_at)
       OR (OLD.resolved_at IS NOT NULL AND NEW.resolved_at IS DISTINCT FROM OLD.resolved_at) THEN
        RAISE EXCEPTION 'legal_court_notification content is immutable';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER legal_court_notification_guard BEFORE UPDATE OR DELETE ON legal_court_notification
    FOR EACH ROW EXECUTE FUNCTION legal_court_notification_guard();

-- Drafts made for an obligation. Append-only; a withdrawn draft is followed by a new row.
CREATE TABLE legal_court_notification_reply (
    reply_id UUID PRIMARY KEY REFERENCES legal_reply (reply_id),
    notification_id UUID NOT NULL REFERENCES legal_court_notification (notification_id),
    linked_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX legal_court_notification_reply_notification ON legal_court_notification_reply (notification_id);

CREATE TABLE legal_court_notification_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    notification_id UUID REFERENCES legal_court_notification (notification_id),
    actor_subject VARCHAR(255) NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('LIST', 'READ', 'DRAFT', 'ESCALATE', 'REMATCH')),
    result_count INTEGER NOT NULL DEFAULT 1 CHECK (result_count >= 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((notification_id IS NULL) = (action = 'LIST'))
);

CREATE TRIGGER legal_court_notification_trigger_append_only BEFORE UPDATE OR DELETE ON legal_court_notification_trigger
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_court_notification_reply_append_only BEFORE UPDATE OR DELETE ON legal_court_notification_reply
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_court_notification_audit_append_only BEFORE UPDATE OR DELETE ON legal_court_notification_audit
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_court_notification_trigger_no_truncate BEFORE TRUNCATE ON legal_court_notification_trigger
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_court_notification_no_truncate BEFORE TRUNCATE ON legal_court_notification
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_court_notification_reply_no_truncate BEFORE TRUNCATE ON legal_court_notification_reply
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_court_notification_audit_no_truncate BEFORE TRUNCATE ON legal_court_notification_audit
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();

-- A statutory deadline (from the triggering event) is a fourth due-date source for a reply.
ALTER TABLE legal_reply DROP CONSTRAINT legal_reply_due_source_check;
ALTER TABLE legal_reply ADD CONSTRAINT legal_reply_due_source_check
    CHECK (due_source IN ('REQUEST', 'JURISDICTION_PACK', 'CONFIGURED_DEFAULT', 'STATUTORY'));
