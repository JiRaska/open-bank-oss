-- ADR-0392: validate the record-only CHECKs V26 added NOT VALID. VALIDATE CONSTRAINT takes SHARE
-- UPDATE EXCLUSIVE on the parent and each partition, so reads and writes continue during the scan.
-- It cannot fail on legacy data: both columns were added NULL in V26 and the constraints have
-- rejected any violating write since.
SET LOCAL lock_timeout = '5s';

ALTER TABLE transactions VALIDATE CONSTRAINT ck_transactions_record_only_producer;
ALTER TABLE transactions VALIDATE CONSTRAINT ck_transactions_record_only_pair;

-- Rollback: none needed. Validation only flips pg_constraint.convalidated; reverting the
-- application leaves a validated constraint that older binaries (which never write these columns)
-- satisfy. To undo V26 itself, follow the rollback note at the end of V26.
