-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- Rollback: stop calling the legal-case endpoints and retain every case, instrument revision and
-- audit row as legal review evidence. Do not drop or rewrite this append-only history.

CREATE TABLE legal_case (
    case_id UUID PRIMARY KEY,
    reference VARCHAR(200) NOT NULL UNIQUE,
    restricted BOOLEAN NOT NULL,
    current_revision INTEGER NOT NULL CHECK (current_revision >= 1),
    assignee VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE legal_case_revision (
    case_id UUID NOT NULL REFERENCES legal_case (case_id),
    revision INTEGER NOT NULL CHECK (revision >= 1),
    reference VARCHAR(200) NOT NULL,
    restricted BOOLEAN NOT NULL,
    assignee VARCHAR(255),
    digest CHAR(64) NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    actor_subject VARCHAR(255) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (case_id, revision)
);

CREATE TABLE legal_instrument (
    instrument_id UUID PRIMARY KEY,
    case_id UUID NOT NULL REFERENCES legal_case (case_id),
    current_revision INTEGER NOT NULL CHECK (current_revision >= 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (case_id, instrument_id)
);

CREATE TABLE legal_instrument_revision (
    case_id UUID NOT NULL,
    instrument_id UUID NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 1),
    kind VARCHAR(32) NOT NULL CHECK (kind IN ('ENFORCEMENT', 'INFO_REQUEST', 'INSOLVENCY')),
    jurisdiction VARCHAR(2) NOT NULL,
    subject_party_id UUID NOT NULL,
    issued_at TIMESTAMPTZ NOT NULL,
    served_at TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    trigger_at TIMESTAMPTZ NOT NULL,
    known_at TIMESTAMPTZ NOT NULL,
    authority_reference VARCHAR(200) NOT NULL,
    evidence_reference VARCHAR(512) NOT NULL,
    evidence_digest CHAR(64) NOT NULL CHECK (evidence_digest ~ '^[0-9a-f]{64}$'),
    pack_revision VARCHAR(128) NOT NULL,
    review_data JSONB NOT NULL CHECK (jsonb_typeof(review_data) = 'object' AND review_data <> '{}'::jsonb),
    snapshot_digest CHAR(64) NOT NULL CHECK (snapshot_digest ~ '^[0-9a-f]{64}$'),
    verification_status VARCHAR(32) NOT NULL DEFAULT 'REVIEW_REQUIRED'
        CHECK (verification_status = 'REVIEW_REQUIRED'),
    actor_subject VARCHAR(255) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (case_id, instrument_id) REFERENCES legal_instrument (case_id, instrument_id),
    PRIMARY KEY (case_id, instrument_id, revision),
    CHECK (
        (kind IN ('ENFORCEMENT', 'INFO_REQUEST') AND served_at IS NOT NULL AND published_at IS NULL)
        OR (kind = 'INSOLVENCY' AND published_at IS NOT NULL AND served_at IS NULL)
    ),
    CHECK (trigger_at >= issued_at),
    CHECK (known_at >= trigger_at)
);

CREATE TABLE legal_case_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    case_id UUID REFERENCES legal_case (case_id),
    actor_subject VARCHAR(255) NOT NULL,
    action VARCHAR(32) NOT NULL CHECK (action IN (
        'CREATE', 'LIST', 'READ_DETAIL', 'ASSIGN', 'REVISE_INSTRUMENT', 'READ_TIMELINE'
    )),
    object_revision INTEGER,
    result_count INTEGER NOT NULL DEFAULT 1 CHECK (result_count >= 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((case_id IS NULL AND action = 'LIST') OR (case_id IS NOT NULL AND action <> 'LIST'))
);

CREATE INDEX legal_case_visibility_order ON legal_case (restricted, created_at DESC, case_id DESC);
CREATE INDEX legal_instrument_case ON legal_instrument (case_id, instrument_id);
CREATE INDEX legal_case_audit_case ON legal_case_audit (case_id, id);
CREATE INDEX legal_case_audit_actor ON legal_case_audit (actor_subject, id);

CREATE TRIGGER legal_case_revision_append_only
    BEFORE UPDATE OR DELETE ON legal_case_revision
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_case_revision_no_truncate
    BEFORE TRUNCATE ON legal_case_revision
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_instrument_revision_append_only
    BEFORE UPDATE OR DELETE ON legal_instrument_revision
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_instrument_revision_no_truncate
    BEFORE TRUNCATE ON legal_instrument_revision
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
CREATE TRIGGER legal_case_audit_append_only
    BEFORE UPDATE OR DELETE ON legal_case_audit
    FOR EACH ROW EXECUTE FUNCTION legal_isds_append_only();
CREATE TRIGGER legal_case_audit_no_truncate
    BEFORE TRUNCATE ON legal_case_audit
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();
