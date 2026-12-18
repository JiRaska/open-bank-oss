-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- ADR-0406 D7: the restricted (tipping-off) scope of a JIT admin elevation. A separate, explicit
-- flag, never implied by WRITE or by a legal role; usable only once a DIFFERENT person approved it,
-- in every environment, and granted for at most 30 minutes. Every request under it is logged with
-- the case id it touched (the id only, never content).
--
-- Rollback: additive only. Existing rows default to restricted = FALSE and their log hashes are
-- unchanged (the restricted fields are hashed only when TRUE). To withdraw the scope, revert the
-- writer; never drop these columns, the log is audit evidence.

ALTER TABLE legal_admin_elevation
    ADD COLUMN restricted BOOLEAN NOT NULL DEFAULT FALSE;

-- A restricted elevation is never self-granted and never outlives 30 minutes, whatever the code does.
ALTER TABLE legal_admin_elevation
    ADD CONSTRAINT legal_admin_elevation_restricted_approved
        CHECK (NOT restricted OR granted_at IS NULL OR (approved_by IS NOT NULL AND approved_by <> subject)),
    ADD CONSTRAINT legal_admin_elevation_restricted_ttl
        CHECK (NOT restricted OR expires_at IS NULL OR expires_at <= granted_at + INTERVAL '30 minutes');

ALTER TABLE legal_admin_elevation_log
    ADD COLUMN restricted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN case_id UUID,
    ADD CONSTRAINT legal_admin_elevation_log_case_only_restricted
        CHECK (case_id IS NULL OR (restricted AND event = 'REQUEST'));
