-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- ISDS hardening: signature verification results, append-only delivery-info versions with the
-- legal delivery basis, a row lease replacing the session advisory lock (no JDBC connection is
-- held across an ISDS HTTP call any more), reconciliation runs, and an audit of every read.
--
-- Rollback: additive only. Stop the importer and the review API, then revert the writer; keep
-- every table below under the legal retention policy. The two append-only tables are evidence:
-- never drop them, and never disable their triggers to "fix" a row.

CREATE TABLE legal_isds_signature_check (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    evidence_id UUID NOT NULL REFERENCES legal_isds_evidence (evidence_id),
    artifact VARCHAR(16) NOT NULL CHECK (artifact IN ('MESSAGE', 'DELIVERY_INFO')),
    delivery_info_version INTEGER CHECK (delivery_info_version >= 1),
    status VARCHAR(16) NOT NULL CHECK (status IN ('VERIFIED', 'UNVERIFIED')),
    reason VARCHAR(48) NOT NULL,
    timestamp_status VARCHAR(16) NOT NULL CHECK (timestamp_status IN ('VERIFIED', 'ABSENT', 'INVALID')),
    signing_time TIMESTAMPTZ,
    timestamp_time TIMESTAMPTZ,
    signer_certificate_sha256 CHAR(64) CHECK (signer_certificate_sha256 ~ '^[0-9a-f]{64}$'),
    verifier_version INTEGER NOT NULL CHECK (verifier_version >= 1),
    checked_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX legal_isds_signature_check_evidence ON legal_isds_signature_check (evidence_id, artifact, id DESC);

CREATE TABLE legal_isds_delivery_info_version (
    receipt_id UUID NOT NULL REFERENCES legal_delivery_inbox (receipt_id),
    version INTEGER NOT NULL CHECK (version >= 1),
    signed_delivery_info BYTEA NOT NULL CHECK (octet_length(signed_delivery_info) BETWEEN 1 AND 26214400),
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    signature_status VARCHAR(16) NOT NULL CHECK (signature_status IN ('VERIFIED', 'UNVERIFIED')),
    message_status SMALLINT,
    delivery_time TIMESTAMPTZ,
    acceptance_time TIMESTAMPTZ,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (receipt_id, version),
    UNIQUE (receipt_id, content_sha256)
);

-- Current legal-delivery view of a receipt. Derived ONLY from VERIFIED delivery-info versions.
CREATE TABLE legal_isds_delivery_tracking (
    receipt_id UUID PRIMARY KEY REFERENCES legal_delivery_inbox (receipt_id),
    mailbox VARCHAR(123) NOT NULL,
    delivery_id VARCHAR(19) NOT NULL,
    tracking_state VARCHAR(16) NOT NULL CHECK (tracking_state IN ('TRACKING', 'FINAL', 'EXPIRED')),
    delivery_basis VARCHAR(16) NOT NULL
        CHECK (delivery_basis IN ('PENDING', 'ACCEPTED', 'FICTION', 'UNDELIVERABLE', 'UNVERIFIED')),
    message_status SMALLINT,
    delivery_time TIMESTAMPTZ,
    acceptance_time TIMESTAMPTZ,
    fiction_date DATE,
    legal_delivery_date DATE,
    first_seen TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    next_check_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX legal_isds_delivery_tracking_due ON legal_isds_delivery_tracking (mailbox, next_check_at)
    WHERE tracking_state = 'TRACKING';

CREATE FUNCTION legal_isds_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$;
CREATE TRIGGER legal_isds_signature_check_append_only BEFORE UPDATE OR DELETE ON legal_isds_signature_check
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_isds_delivery_info_version_append_only BEFORE UPDATE OR DELETE ON legal_isds_delivery_info_version
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();

-- Mailbox lease: a short UPDATE claims it, so no connection is pinned for the length of a run.
CREATE TABLE legal_isds_poll_lease (
    mailbox VARCHAR(123) PRIMARY KEY,
    holder UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

ALTER TABLE legal_isds_poll_run
    ADD COLUMN run_kind VARCHAR(16) NOT NULL DEFAULT 'POLL' CHECK (run_kind IN ('POLL', 'RECONCILE')),
    ADD COLUMN failure_kind VARCHAR(24)
        CHECK (failure_kind IN ('AUTH', 'TRANSPORT', 'PROTOCOL', 'STORAGE', 'SATURATED', 'LEASE_LOST'));

-- Every read is audited. Reads without a receipt (queue listing, run history) go here.
CREATE TABLE legal_inbox_access_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_subject VARCHAR(255) NOT NULL,
    action VARCHAR(32) NOT NULL CHECK (action IN ('LIST', 'ISDS_RUNS')),
    page_offset INTEGER CHECK (page_offset >= 0),
    result_count INTEGER NOT NULL CHECK (result_count >= 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

ALTER TABLE legal_inbox_audit DROP CONSTRAINT legal_inbox_audit_action_check;
ALTER TABLE legal_inbox_audit ADD CONSTRAINT legal_inbox_audit_action_check
    CHECK (action IN ('DOWNLOAD_MESSAGE', 'DOWNLOAD_DELIVERY', 'EXTRACT', 'READ_DRAFT', 'READ_RECEIPT', 'ASSIGN'));
