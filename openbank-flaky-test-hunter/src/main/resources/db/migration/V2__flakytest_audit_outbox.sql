-- SPDX-License-Identifier: AGPL-3.0-only
-- Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
-- A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
--
-- Durable handoff for AI provenance (ADR-0031 D5), using the ADR-0327 V2 repository kernel.
-- Rollback disables the dispatcher but retains unsent evidence for later recovery.
-- Destructive rollback: export every non-SENT row first, then DROP TABLE flakytest_audit_outbox
-- and DROP SEQUENCE flakytest_audit_outbox_seq.
CREATE SEQUENCE flakytest_audit_outbox_seq INCREMENT BY 50;

CREATE TABLE flakytest_audit_outbox (
    id BIGINT PRIMARY KEY DEFAULT nextval('flakytest_audit_outbox_seq'),
    event_id UUID NOT NULL UNIQUE,
    aggregate_id UUID NOT NULL,
    event_type TEXT NOT NULL,
    payload TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    sent_at TIMESTAMPTZ,
    last_error TEXT,
    synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    claimed_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ
);

CREATE INDEX ix_flakytest_audit_outbox_claim
    ON flakytest_audit_outbox (created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');

CREATE INDEX ix_flakytest_audit_outbox_inflight_aggregate
    ON flakytest_audit_outbox (aggregate_id, created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
