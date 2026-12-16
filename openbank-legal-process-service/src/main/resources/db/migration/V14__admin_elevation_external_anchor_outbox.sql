-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- ADR-0406 D4: forward every committed local head to audit-service. Its independently stored,
-- monotonic watermark is authoritative for tail completeness; V13's local head is only a race
-- guard and cannot establish integrity after privileged local tampering or a legacy migration.
-- The outbox row commits atomically with the log row and local head. No network call occurs in
-- the elevation transaction.
-- Rollback: stop the relay and reader, then drop this outbox table;
-- never delete audit-service's persisted watermark.

CREATE TABLE legal_admin_elevation_anchor_outbox (
    event_id UUID PRIMARY KEY,
    seq BIGINT NOT NULL UNIQUE,
    hash CHAR(64) NOT NULL CHECK (hash ~ '^[0-9a-f]{64}$'),
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    delivered_at TIMESTAMPTZ,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_error VARCHAR(128)
);

CREATE INDEX legal_admin_elevation_anchor_outbox_pending
    ON legal_admin_elevation_anchor_outbox (created_at)
    WHERE delivered_at IS NULL;
