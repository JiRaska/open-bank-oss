-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

-- ADR-0252: a reservation keeps its verified origin across Temporal retries and cleanup.
-- Rollback: disable new synthetic placement, drain the pilot holds, then roll back the app.
-- Keep this additive column so an older writer can continue to use the default false.
ALTER TABLE balance_holds ADD COLUMN synthetic BOOLEAN NOT NULL DEFAULT FALSE;

-- Legacy projection markers have unknown origin. Do not silently relabel them.
ALTER TABLE ledger_projection_event ADD COLUMN synthetic BOOLEAN;
