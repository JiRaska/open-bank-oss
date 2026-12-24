-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- #16898, CONTRACT step: removes the plaintext tax ids. Deploy it only after runbook 0038 step 5, with
-- the backfill finished and PARTY_TAX_ID_STORAGE_MODE=encrypted.
--
-- The column stays, empty: pods of the previous release still map it during a rolling deploy. A later
-- release stops mapping it and drops it.
--
-- PostgreSQL keeps the old row versions until a vacuum, and backups and WAL keep them until they expire.
--
-- Rollback note: none from this database. The value then exists only in tax_id_ciphertext, or in a
-- backup taken before this ran.

UPDATE parties SET tax_id = NULL, tax_id_verified_at = NULL WHERE tax_id IS NOT NULL;
