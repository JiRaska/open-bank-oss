-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- ADR-0397 D2/D5 (#16324): four-eyes confirmed restriction effects of a legal instrument and the
-- transactional outbox that projects them to the ledger fence and openbank.restriction.snapshots.
-- Rollback: set legal.restriction.relay.enabled=false (nothing leaves the service) and keep every
-- row: revisions and outbox rows are legal evidence of what was decided and projected, and the
-- ledger/account copies are keyed by (restrictionId, revision). Never drop or renumber revisions.

CREATE TABLE legal_restriction (
    restriction_id UUID PRIMARY KEY,
    case_id UUID NOT NULL REFERENCES legal_case (case_id),
    instrument_id UUID NOT NULL,
    legal_kind VARCHAR(32) NOT NULL CHECK (legal_kind IN ('ENFORCEMENT', 'INSOLVENCY')),
    scope_type VARCHAR(16) NOT NULL CHECK (scope_type IN ('PARTY', 'ACCOUNT', 'POCKET')),
    scope_id UUID NOT NULL,
    scope_currency CHAR(3),
    tipping_off VARCHAR(16) NOT NULL CHECK (tipping_off IN ('NONE', 'RESTRICTED')),
    current_revision BIGINT NOT NULL CHECK (current_revision >= 1),
    confirmed_revision BIGINT CHECK (confirmed_revision IS NULL OR confirmed_revision >= 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (case_id, instrument_id) REFERENCES legal_instrument (case_id, instrument_id),
    CHECK ((scope_type = 'POCKET') = (scope_currency IS NOT NULL)),
    CHECK (confirmed_revision IS NULL OR confirmed_revision <= current_revision)
);

-- One row per proposed revision. Every effect-driving field is here and covered by content_sha256;
-- the checker confirms that digest. Only confirmation columns may change, once, by another person.
CREATE TABLE legal_restriction_revision (
    restriction_id UUID NOT NULL REFERENCES legal_restriction (restriction_id),
    revision BIGINT NOT NULL CHECK (revision >= 1),
    instrument_revision INTEGER NOT NULL CHECK (instrument_revision >= 1),
    disposition VARCHAR(16) NOT NULL CHECK (disposition IN ('HOLD', 'RELEASE')),
    extent_type VARCHAR(16) CHECK (extent_type IN ('FULL', 'LIMITED')),
    extent_value NUMERIC(19, 4) CHECK (extent_value IS NULL OR extent_value > 0),
    extent_currency CHAR(3),
    content_sha256 CHAR(64) NOT NULL CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    proposed_by VARCHAR(255) NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    confirmed_by VARCHAR(255),
    confirmed_at TIMESTAMPTZ,
    PRIMARY KEY (restriction_id, revision),
    CHECK ((disposition = 'RELEASE') = (extent_type IS NULL)),
    CHECK ((extent_type = 'LIMITED') = (extent_value IS NOT NULL AND extent_currency IS NOT NULL)),
    CHECK ((confirmed_by IS NULL) = (confirmed_at IS NULL)),
    -- Maker != checker in the table too, not only in the domain.
    CHECK (confirmed_by IS NULL OR confirmed_by <> proposed_by),
    CHECK (confirmed_by IS NULL OR confirmed_by NOT LIKE 'service-account-%')
);

CREATE FUNCTION legal_restriction_revision_guard() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'legal_restriction_revision is append-only';
    END IF;
    IF OLD.confirmed_by IS NOT NULL
        OR NEW.confirmed_by IS NULL
        OR (NEW.restriction_id, NEW.revision, NEW.instrument_revision, NEW.disposition, NEW.extent_type,
            NEW.extent_value, NEW.extent_currency, NEW.content_sha256, NEW.proposed_by, NEW.proposed_at)
            IS DISTINCT FROM
           (OLD.restriction_id, OLD.revision, OLD.instrument_revision, OLD.disposition, OLD.extent_type,
            OLD.extent_value, OLD.extent_currency, OLD.content_sha256, OLD.proposed_by, OLD.proposed_at) THEN
        RAISE EXCEPTION 'a restriction revision may only be confirmed, once, without changing its terms';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER legal_restriction_revision_guard
    BEFORE UPDATE OR DELETE ON legal_restriction_revision
    FOR EACH ROW EXECUTE FUNCTION legal_restriction_revision_guard();
CREATE TRIGGER legal_restriction_revision_no_truncate
    BEFORE TRUNCATE ON legal_restriction_revision
    FOR EACH STATEMENT EXECUTE FUNCTION legal_evidence_no_truncate();

-- Transactional outbox: written in the confirming transaction, relayed without holding a JDBC
-- connection across the network call. TOPIC = openbank.restriction.snapshots, LEDGER = the fence PUT.
CREATE TABLE legal_restriction_outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    restriction_id UUID NOT NULL,
    revision BIGINT NOT NULL,
    target VARCHAR(16) NOT NULL CHECK (target IN ('TOPIC', 'LEDGER')),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    delivered_at TIMESTAMPTZ,
    outcome VARCHAR(32),
    failed_at TIMESTAMPTZ,
    last_failure VARCHAR(64),
    FOREIGN KEY (restriction_id, revision) REFERENCES legal_restriction_revision (restriction_id, revision),
    UNIQUE (restriction_id, revision, target),
    CHECK (delivered_at IS NULL OR failed_at IS NULL)
);

CREATE INDEX legal_restriction_outbox_due ON legal_restriction_outbox (next_attempt_at, id)
    WHERE delivered_at IS NULL AND failed_at IS NULL;
CREATE INDEX legal_restriction_case ON legal_restriction (case_id, created_at);

ALTER TABLE legal_case_audit DROP CONSTRAINT legal_case_audit_action_check;
ALTER TABLE legal_case_audit ADD CONSTRAINT legal_case_audit_action_check CHECK (action IN (
    'CREATE', 'LIST', 'READ_DETAIL', 'ASSIGN', 'REVISE_INSTRUMENT', 'READ_TIMELINE',
    'PROPOSE_RESTRICTION', 'CONFIRM_RESTRICTION', 'READ_RESTRICTIONS'
));
