-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- Restricted grants require one explicitly approved case. Existing global grants have no
-- case and the application refuses their use and approval. They may still be ended normally.
-- Do not infer a case or rewrite the append-only audit chain for legacy rows.
-- Rollback: disable elevation and reconcile active grants before reverting the application;
-- retain these columns and the audit evidence.

ALTER TABLE legal_admin_elevation ADD COLUMN restricted_case_id UUID;
ALTER TABLE legal_admin_elevation
    ADD CONSTRAINT legal_admin_elevation_single_case
        CHECK ((restricted AND (restricted_case_id IS NOT NULL OR status = 'ENDED'))
            OR (NOT restricted AND restricted_case_id IS NULL)) NOT VALID;

ALTER TABLE legal_admin_elevation_log ADD COLUMN scope_case_id UUID;
ALTER TABLE legal_admin_elevation_log
    ADD CONSTRAINT legal_admin_elevation_log_scope_case CHECK (scope_case_id IS NULL OR restricted);
