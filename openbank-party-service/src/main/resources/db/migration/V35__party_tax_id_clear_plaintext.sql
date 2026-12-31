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

-- While this waits for its lock, new writers queue behind it. Give up instead: the pod does not start and a
-- restart tries again.
SET LOCAL lock_timeout = '10s';

DO $$
DECLARE
    unverified BIGINT;
BEGIN
    -- Held until the migration commits. EXCLUSIVE also waits for a transaction that has locked a row and will
    -- write it later; a weaker mode would deadlock with it at the UPDATE below. Plain reads go on.
    LOCK TABLE parties IN EXCLUSIVE MODE;
    SELECT count(*) INTO unverified
      FROM parties
     WHERE tax_id ~ '[^[:space:]]'
       AND (tax_id_verified_at IS NULL OR tax_id_ciphertext IS NULL OR tax_id_blind_index IS NULL);
    IF unverified > 0 THEN
        RAISE EXCEPTION 'tax_id backfill is not verified for % row(s); nothing was removed (runbook 0038)', unverified;
    END IF;
END $$;

UPDATE parties SET tax_id = NULL, tax_id_verified_at = NULL WHERE tax_id IS NOT NULL;
