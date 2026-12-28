-- Only a verified initiation can set this flag. Historical keys prove no ownership.
-- Rollback: revoke access for the PSD2 client and revert the writer before dropping
-- initiated_by_psd2. Keep the column through a rollback to preserve recorded ownership.
SET LOCAL lock_timeout = '5s';

ALTER TABLE domestic_payments
    ADD COLUMN initiated_by_psd2 BOOLEAN NOT NULL DEFAULT FALSE;
