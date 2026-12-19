-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- ADR-0406 D4: retain the committed chain head independently of the newest log row. The hash chain
-- detects edits and interior deletion; this head also makes deletion of the newest row visible.
-- Rollback: revert the writer first, then drop legal_admin_elevation_chain_head. Never reset the
-- head of a live chain. This is a transactional database anchor, not an externally signed checkpoint.

CREATE TABLE legal_admin_elevation_chain_head (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    last_seq BIGINT NOT NULL CHECK (last_seq >= 0),
    last_hash CHAR(64) NOT NULL CHECK (last_hash ~ '^[0-9a-f]{64}$')
);

INSERT INTO legal_admin_elevation_chain_head (singleton, last_seq, last_hash)
SELECT
    TRUE,
    COALESCE(max(seq), 0),
    COALESCE(
        (SELECT record_hash FROM legal_admin_elevation_log ORDER BY seq DESC LIMIT 1),
        repeat('0', 64)
    )
FROM legal_admin_elevation_log;
