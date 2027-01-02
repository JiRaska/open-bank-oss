-- ADR-0374 D3: a payment can be HELD before it is sent. The status column is a VARCHAR(32) without a
-- check on its values, so the new value needs no schema change.
--   held_at   when the payment was held. The hold ends in rejection 48 hours after it.
-- Nullable, no default: metadata-only, no backfill. NULL means the payment was never held, which is also
-- what an earlier release writes while both releases run.
--
-- An earlier release cannot read a HELD row, so nothing may write HELD until every pod runs a release
-- that knows it.
--
-- ROLLBACK: first make sure that no payment is HELD:
--   SELECT count(*) FROM sepa_payments WHERE status = 'HELD';
-- then roll the code back. The column can stay. To remove it:
--   ALTER TABLE sepa_payments DROP COLUMN held_at;
-- (PostgreSQL drops the index of V22 with the column.)
SET LOCAL lock_timeout = '5s';

ALTER TABLE sepa_payments ADD COLUMN held_at TIMESTAMPTZ;
