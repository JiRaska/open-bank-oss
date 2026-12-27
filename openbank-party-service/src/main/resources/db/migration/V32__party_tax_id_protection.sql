-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- #16898, EXPAND step: room for the encrypted tax id next to the plaintext `tax_id`.
--
--   tax_id_ciphertext         OpenBao Transit envelope (vault:v<N>:...), sealed with associated data that
--                             names this row's party_id, so it does not open when copied to another row
--   tax_id_blind_index        keyed, domain-separated HMAC of the normalised value: exact search only
--   tax_id_index_key_version  which index pepper produced it
--   tax_id_verified_at        when the ciphertext was last opened and compared equal to the plaintext;
--                             the later CONTRACT migration refuses to run while any row lacks it
--
-- Additive and nullable: no row is modified and no existing reader is affected. Not unique: two
-- records may legitimately carry the same tax id (a duplicate awaiting a merge, ADR-0179).
--
-- Rollback note: the image that ships this migration reads these columns in EVERY storage mode, so
-- dropping them under it fails every read of a party (42703). In this order:
--   1. set PARTY_TAX_ID_STORAGE_MODE=plaintext; every row must still have its tax_id
--   2. deploy the previous image, which does not know the columns, and wait until no newer pod is left
--   3. run:
--      DROP INDEX IF EXISTS idx_parties_tax_id_blind_index;
--      DROP INDEX IF EXISTS idx_parties_tax_id_unverified;
--      ALTER TABLE parties DROP COLUMN IF EXISTS tax_id_ciphertext, DROP COLUMN IF EXISTS tax_id_blind_index,
--        DROP COLUMN IF EXISTS tax_id_index_key_version, DROP COLUMN IF EXISTS tax_id_verified_at;
--      DELETE FROM flyway_schema_history WHERE version = '32';
--      Without the last line this version counts as applied, and a later deploy finds no columns.
-- NOT safe once mode `encrypted` has written a row: that value exists only in tax_id_ciphertext.

ALTER TABLE parties ADD COLUMN IF NOT EXISTS tax_id_ciphertext TEXT;
ALTER TABLE parties ADD COLUMN IF NOT EXISTS tax_id_blind_index VARCHAR(64);
ALTER TABLE parties ADD COLUMN IF NOT EXISTS tax_id_index_key_version INTEGER;
ALTER TABLE parties ADD COLUMN IF NOT EXISTS tax_id_verified_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_parties_tax_id_blind_index
    ON parties (tax_id_blind_index) WHERE tax_id_blind_index IS NOT NULL;
-- The backfill's work list: empty once every plaintext has a verified ciphertext.
CREATE INDEX IF NOT EXISTS idx_parties_tax_id_unverified
    ON parties (id) WHERE tax_id IS NOT NULL AND tax_id_verified_at IS NULL;
