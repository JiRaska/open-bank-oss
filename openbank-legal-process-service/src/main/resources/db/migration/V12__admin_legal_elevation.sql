-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Just-in-time admin elevation into the ADR-0397 legal roles (ADR-0406). An ADMIN is denied legal
-- data by default; this records a time-boxed, reasoned take-over of named legal roles, and a
-- hash-chained, append-only log of every lifecycle step and every request made under one.
--
-- V10/V11 are claimed by open legal-process PRs; this file takes V12 so neither collides.
--
-- Rollback: additive only. Set openbank.authz.admin-elevation.enabled=false (the augmentor then
-- grants nothing and every elevated request is a plain ADMIN request, i.e. denied), then revert the
-- writer. The nullable triager_sub column can stay. Both new tables are audit evidence: never drop,
-- update or truncate the log, and never disable its trigger to "fix" a row.

CREATE TABLE legal_admin_elevation (
    elevation_id UUID PRIMARY KEY,
    subject VARCHAR(256) NOT NULL,
    roles TEXT[] NOT NULL CHECK (cardinality(roles) >= 1),
    access VARCHAR(8) NOT NULL CHECK (access IN ('READ', 'WRITE')),
    reason VARCHAR(2000) NOT NULL CHECK (length(btrim(reason)) >= 20),
    ticket_ref VARCHAR(64) NOT NULL CHECK (ticket_ref ~ '^(#[0-9]+|[A-Z][A-Z0-9]+-[0-9]+)$'),
    status VARCHAR(24) NOT NULL CHECK (status IN ('PENDING_APPROVAL', 'ACTIVE', 'ENDED')),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    approved_by VARCHAR(256),
    granted_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    ended_at TIMESTAMPTZ,
    -- Maker is never checker (same rule as legal replies).
    CHECK (approved_by IS NULL OR approved_by <> subject),
    CHECK (
        (
            status = 'PENDING_APPROVAL' AND approved_by IS NULL AND granted_at IS NULL
            AND expires_at IS NULL AND ended_at IS NULL
        )
        OR (
            status = 'ACTIVE' AND granted_at IS NOT NULL AND expires_at IS NOT NULL
            AND expires_at > granted_at AND ended_at IS NULL
        )
        OR (
            status = 'ENDED' AND ended_at IS NOT NULL AND (
                (approved_by IS NULL AND granted_at IS NULL AND expires_at IS NULL)
                OR (granted_at IS NOT NULL AND expires_at IS NOT NULL AND expires_at > granted_at)
            )
        )
    )
);

-- ADR-0406 D7: who may still see a receipt they triaged as restricted. The verified token's sub, since
-- a username can be re-issued to another person. NULL means nobody: rows written before this column,
-- and triage by a machine, under an admin elevation or without a directly held intake role.
ALTER TABLE legal_receipt_classification ADD COLUMN triager_sub VARCHAR(256) CHECK (length(btrim(triager_sub)) > 0);

-- At most one open elevation per admin.
CREATE UNIQUE INDEX legal_admin_elevation_one_open
    ON legal_admin_elevation (subject) WHERE status IN ('PENDING_APPROVAL', 'ACTIVE');

CREATE TABLE legal_admin_elevation_log (
    -- Assigned by the writer as chain head + 1 (V13) under the chain lock. Never an identity or a
    -- sequence: those skip a number when an append rolls back, and audit-service then rejects every
    -- later commitment as a gap.
    seq BIGINT PRIMARY KEY CHECK (seq > 0),
    elevation_id UUID NOT NULL REFERENCES legal_admin_elevation (elevation_id),
    event VARCHAR(16) NOT NULL CHECK (event IN ('REQUESTED', 'APPROVED', 'GRANTED', 'ENDED', 'REQUEST')),
    actor_subject VARCHAR(256) NOT NULL,
    http_method VARCHAR(8),
    path VARCHAR(512),
    roles TEXT[] NOT NULL,
    access VARCHAR(8) NOT NULL,
    reason VARCHAR(2000) NOT NULL,
    ticket_ref VARCHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    prev_hash CHAR(64) NOT NULL,
    record_hash CHAR(64) NOT NULL UNIQUE
);

CREATE FUNCTION legal_admin_elevation_log_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$;
CREATE TRIGGER legal_admin_elevation_log_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON legal_admin_elevation_log
    FOR EACH STATEMENT EXECUTE FUNCTION legal_admin_elevation_log_append_only();
