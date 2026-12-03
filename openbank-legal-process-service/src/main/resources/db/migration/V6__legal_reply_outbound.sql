-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Outbound replies to authorities (cooperation duty) over ISDS CreateMessage: drafts with their
-- legal basis and declared disclosure scope, maker-checker approval, a transactional outbox with
-- a row lease for exactly-once sending, append-only send attempts and delivery events, and a
-- write-once (WORM) evidence index.
--
-- Rollback: additive only. Set legal.reply.send.enabled=false, stop the reply API, then revert
-- the writer. Keep every table below under the legal retention policy: sent replies, attempts,
-- delivery events and WORM objects are evidence. Never drop them and never disable a trigger to
-- "fix" a row; a wrong reply is corrected by a NEW reply, not by editing the old one.

-- Triage of an inbound request, by intake or counsel (never by the reply's maker): whether it is
-- tipping-off restricted, and which legal bases a reply to it may cite. Append-only; the latest
-- row applies. Restricted is monotonic: once a receipt is restricted, no later row may lower it.
CREATE TABLE legal_receipt_classification (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    receipt_id UUID NOT NULL REFERENCES legal_delivery_inbox (receipt_id),
    restricted BOOLEAN NOT NULL,
    allowed_bases TEXT[] NOT NULL CHECK (cardinality(allowed_bases) >= 1),
    reason VARCHAR(500) NOT NULL CHECK (length(trim(reason)) > 0),
    classified_by VARCHAR(255) NOT NULL,
    classified_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK (allowed_bases <@ ARRAY['COURT_CIVIL_PROCEEDINGS', 'COURT_EXECUTOR', 'INSOLVENCY_ADMINISTRATOR',
        'TAX_ADMINISTRATION', 'CUSTOMS_ADMINISTRATION', 'CRIMINAL_PROCEEDINGS', 'FINANCIAL_INTELLIGENCE_UNIT']::text[]),
    -- A request that may be answered on a criminal or FIU basis is restricted, always.
    CHECK (restricted OR NOT (allowed_bases && ARRAY['CRIMINAL_PROCEEDINGS', 'FINANCIAL_INTELLIGENCE_UNIT']::text[]))
);
CREATE INDEX legal_receipt_classification_latest ON legal_receipt_classification (receipt_id, id DESC);

CREATE FUNCTION legal_receipt_classification_monotonic() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT NEW.restricted AND EXISTS (
        SELECT 1 FROM legal_receipt_classification WHERE receipt_id = NEW.receipt_id AND restricted) THEN
        RAISE EXCEPTION 'a restricted receipt cannot be reclassified as unrestricted';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER legal_receipt_classification_monotonic BEFORE INSERT ON legal_receipt_classification
    FOR EACH ROW EXECUTE FUNCTION legal_receipt_classification_monotonic();

CREATE TABLE legal_reply (
    reply_id UUID PRIMARY KEY,
    receipt_id UUID NOT NULL REFERENCES legal_delivery_inbox (receipt_id),
    version INTEGER NOT NULL DEFAULT 0 CHECK (version >= 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('DRAFT', 'APPROVED', 'SENT', 'WITHDRAWN')),
    legal_basis VARCHAR(40) NOT NULL CHECK (legal_basis IN (
        'COURT_CIVIL_PROCEEDINGS', 'COURT_EXECUTOR', 'INSOLVENCY_ADMINISTRATOR', 'TAX_ADMINISTRATION',
        'CUSTOMS_ADMINISTRATION', 'CRIMINAL_PROCEEDINGS', 'FINANCIAL_INTELLIGENCE_UNIT')),
    disclosed_fields TEXT[] NOT NULL CHECK (cardinality(disclosed_fields) >= 1),
    restricted BOOLEAN NOT NULL,
    recipient_box CHAR(7) NOT NULL CHECK (recipient_box ~ '^[a-z0-9]{7}$'),
    recipient_source VARCHAR(24) NOT NULL CHECK (recipient_source IN ('INBOUND_SENDER', 'SUPERVISOR_OVERRIDE')),
    override_reason VARCHAR(500),
    annotation VARCHAR(255) NOT NULL,
    to_hands VARCHAR(50),
    recipient_ref_number VARCHAR(50),
    sender_ref_number VARCHAR(50),
    sender_ident VARCHAR(50) NOT NULL UNIQUE,
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    due_date DATE NOT NULL,
    due_source VARCHAR(24) NOT NULL CHECK (due_source IN ('REQUEST', 'JURISDICTION_PACK', 'CONFIGURED_DEFAULT')),
    maker_subject VARCHAR(255) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    approver_subject VARCHAR(255),
    approved_at TIMESTAMPTZ,
    withdrawn_by VARCHAR(255),
    withdrawn_at TIMESTAMPTZ,
    isds_message_id VARCHAR(19) UNIQUE,
    sent_at TIMESTAMPTZ,
    signed_message_key VARCHAR(251),
    signed_message_sha256 CHAR(64),
    delivery_basis VARCHAR(16) CHECK (delivery_basis IN ('PENDING', 'ACCEPTED', 'FICTION', 'UNDELIVERABLE')),
    delivery_time TIMESTAMPTZ,
    acceptance_time TIMESTAMPTZ,
    delivery_final BOOLEAN NOT NULL DEFAULT false,
    next_delivery_check_at TIMESTAMPTZ,
    -- A tipping-off basis can never produce an unrestricted reply.
    CHECK (restricted OR legal_basis NOT IN ('CRIMINAL_PROCEEDINGS', 'FINANCIAL_INTELLIGENCE_UNIT')),
    CHECK ((recipient_source = 'SUPERVISOR_OVERRIDE') = (override_reason IS NOT NULL)),
    -- Maker ≠ checker and no machine identity approves, enforced below the application too.
    CHECK (approver_subject IS NULL OR approver_subject <> maker_subject),
    CHECK (approver_subject IS NULL OR approver_subject NOT LIKE 'service-account-%'),
    CHECK (status = 'DRAFT' OR status = 'WITHDRAWN' OR (approver_subject IS NOT NULL AND approved_at IS NOT NULL)),
    CHECK (status <> 'SENT' OR (isds_message_id IS NOT NULL AND sent_at IS NOT NULL)),
    CHECK (status <> 'WITHDRAWN' OR (withdrawn_by IS NOT NULL AND withdrawn_at IS NOT NULL))
);
CREATE INDEX legal_reply_receipt ON legal_reply (receipt_id, created_at DESC);
CREATE INDEX legal_reply_open_due ON legal_reply (due_date) WHERE status IN ('DRAFT', 'APPROVED');
CREATE INDEX legal_reply_delivery_due ON legal_reply (next_delivery_check_at)
    WHERE status = 'SENT' AND NOT delivery_final;

-- Content, scope, recipient and authorship are frozen at creation. Lifecycle columns move forward
-- only; set-once columns never change once set. A wrong reply is withdrawn and re-drafted.
CREATE FUNCTION legal_reply_guard() RETURNS trigger LANGUAGE plpgsql AS $$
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
        (OLD.status = 'APPROVED' AND NEW.status = 'SENT')) THEN
        RAISE EXCEPTION 'legal_reply status cannot move from % to %', OLD.status, NEW.status;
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
CREATE TRIGGER legal_reply_guard BEFORE UPDATE OR DELETE ON legal_reply
    FOR EACH ROW EXECUTE FUNCTION legal_reply_guard();

CREATE TABLE legal_reply_attachment (
    reply_id UUID NOT NULL REFERENCES legal_reply (reply_id),
    position SMALLINT NOT NULL CHECK (position BETWEEN 0 AND 19),
    file_name VARCHAR(124) NOT NULL,
    mime_type VARCHAR(64) NOT NULL,
    disclosed_size INTEGER NOT NULL CHECK (disclosed_size BETWEEN 1 AND 10485760),
    content BYTEA NOT NULL CHECK (octet_length(content) = disclosed_size),
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    PRIMARY KEY (reply_id, position)
);

-- Transactional outbox: the row is written in the approval transaction. A worker claims it with a
-- short lease UPDATE and never holds a connection across the ISDS call.
CREATE TABLE legal_reply_outbox (
    reply_id UUID PRIMARY KEY REFERENCES legal_reply (reply_id),
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING', 'SENT', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    lease_holder UUID,
    lease_expires_at TIMESTAMPTZ,
    last_failure_kind VARCHAR(24),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX legal_reply_outbox_due ON legal_reply_outbox (next_attempt_at) WHERE state = 'PENDING';

CREATE TABLE legal_reply_send_attempt (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reply_id UUID NOT NULL REFERENCES legal_reply (reply_id),
    attempt INTEGER NOT NULL CHECK (attempt >= 1),
    holder UUID NOT NULL,
    event VARCHAR(16) NOT NULL CHECK (event IN ('STARTED', 'ACCEPTED', 'RECOVERED', 'NOT_FOUND', 'FAILED')),
    isds_message_id VARCHAR(19),
    failure_kind VARCHAR(24),
    request_sha256 CHAR(64),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((event IN ('ACCEPTED', 'RECOVERED')) = (isds_message_id IS NOT NULL))
);
CREATE INDEX legal_reply_send_attempt_reply ON legal_reply_send_attempt (reply_id, id);

CREATE TABLE legal_reply_delivery_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reply_id UUID NOT NULL REFERENCES legal_reply (reply_id),
    object_key VARCHAR(251) NOT NULL,
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    signature_status VARCHAR(16) NOT NULL CHECK (signature_status IN ('VERIFIED', 'UNVERIFIED')),
    message_status SMALLINT,
    delivery_time TIMESTAMPTZ,
    acceptance_time TIMESTAMPTZ,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (reply_id, content_sha256)
);

CREATE TABLE legal_reply_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reply_id UUID NOT NULL REFERENCES legal_reply (reply_id),
    actor_subject VARCHAR(255) NOT NULL,
    action VARCHAR(24) NOT NULL CHECK (action IN (
        'CREATE', 'RECIPIENT_OVERRIDE', 'READ', 'READ_ATTACHMENT', 'APPROVE', 'WITHDRAW', 'SENT', 'DELIVERY')),
    reply_version INTEGER NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX legal_reply_audit_reply ON legal_reply_audit (reply_id, id);

-- WORM index. Every write-once evidence object, whatever backend holds its bytes.
CREATE TABLE legal_worm_object (
    object_key VARCHAR(251) PRIMARY KEY,
    kind VARCHAR(24) NOT NULL
        CHECK (kind IN ('INBOUND_MESSAGE', 'REPLY_REQUEST', 'REPLY_SIGNED_MESSAGE', 'REPLY_DELIVERY_INFO')),
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    size_bytes INTEGER NOT NULL CHECK (size_bytes >= 1),
    retain_until DATE NOT NULL,
    retention_policy VARCHAR(48) NOT NULL,
    backend VARCHAR(24) NOT NULL CHECK (backend IN ('POSTGRES', 'S3_OBJECT_LOCK')),
    stored_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

-- Local/test backend bytes. Production uses S3 Object Lock (COMPLIANCE) and leaves this empty.
CREATE TABLE legal_worm_blob (
    object_key VARCHAR(251) PRIMARY KEY,
    content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 52428800),
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    retain_until DATE NOT NULL
);

CREATE TRIGGER legal_reply_attachment_append_only BEFORE UPDATE OR DELETE ON legal_reply_attachment
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_reply_send_attempt_append_only BEFORE UPDATE OR DELETE ON legal_reply_send_attempt
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_reply_delivery_event_append_only BEFORE UPDATE OR DELETE ON legal_reply_delivery_event
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_reply_audit_append_only BEFORE UPDATE OR DELETE ON legal_reply_audit
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_worm_object_append_only BEFORE UPDATE OR DELETE ON legal_worm_object
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_receipt_classification_append_only BEFORE UPDATE OR DELETE ON legal_receipt_classification
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_worm_blob_append_only BEFORE UPDATE OR DELETE ON legal_worm_blob
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
-- TRUNCATE bypasses row triggers; refuse it on every evidence table.
CREATE FUNCTION legal_evidence_no_truncate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is evidence and cannot be truncated', TG_TABLE_NAME;
END;
$$;
CREATE TRIGGER legal_reply_no_truncate BEFORE TRUNCATE ON legal_reply
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_reply_attachment_no_truncate BEFORE TRUNCATE ON legal_reply_attachment
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_reply_send_attempt_no_truncate BEFORE TRUNCATE ON legal_reply_send_attempt
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_worm_object_no_truncate BEFORE TRUNCATE ON legal_worm_object
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_worm_blob_no_truncate BEFORE TRUNCATE ON legal_worm_blob
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_reply_delivery_event_no_truncate BEFORE TRUNCATE ON legal_reply_delivery_event
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_reply_audit_no_truncate BEFORE TRUNCATE ON legal_reply_audit
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_receipt_classification_no_truncate BEFORE TRUNCATE ON legal_receipt_classification
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_isds_evidence_no_truncate BEFORE TRUNCATE ON legal_isds_evidence
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_delivery_inbox_no_truncate BEFORE TRUNCATE ON legal_delivery_inbox
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_inbox_audit_no_truncate BEFORE TRUNCATE ON legal_inbox_audit
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_inbox_access_audit_no_truncate BEFORE TRUNCATE ON legal_inbox_access_audit
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();

-- Received evidence becomes append-only too (it was insert-only by convention until now).
CREATE TRIGGER legal_isds_evidence_append_only BEFORE UPDATE OR DELETE ON legal_isds_evidence
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_delivery_inbox_append_only BEFORE UPDATE OR DELETE ON legal_delivery_inbox
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();

ALTER TABLE legal_inbox_audit DROP CONSTRAINT legal_inbox_audit_action_check;
ALTER TABLE legal_inbox_audit ADD CONSTRAINT legal_inbox_audit_action_check
    CHECK (action IN ('DOWNLOAD_MESSAGE', 'DOWNLOAD_DELIVERY', 'EXTRACT', 'READ_DRAFT', 'READ_RECEIPT', 'ASSIGN', 'CLASSIFY'));

ALTER TABLE legal_inbox_access_audit DROP CONSTRAINT legal_inbox_access_audit_action_check;
ALTER TABLE legal_inbox_access_audit ADD CONSTRAINT legal_inbox_access_audit_action_check
    CHECK (action IN ('LIST', 'ISDS_RUNS', 'REPLY_LIST'));
