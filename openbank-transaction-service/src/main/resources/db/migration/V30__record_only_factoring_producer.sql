-- Allow factoring to record an already-posted ledger journal as a durable transaction fact.
-- The partitioned parent constraint is inherited by existing and future partitions.
ALTER TABLE transactions DROP CONSTRAINT ck_transactions_record_only_producer;
ALTER TABLE transactions ADD CONSTRAINT ck_transactions_record_only_producer
    CHECK (record_only_producer IS NULL OR record_only_producer IN ('INTEREST', 'BILLING', 'FACTORING'));

-- Rollback: only when no FACTORING transaction exists, drop this constraint and restore the V26
-- INTEREST/BILLING constraint. Never delete FACTORING rows to make a rollback possible: they are
-- accounting evidence. With FACTORING rows present, retain the constraint and roll back only the
-- application; older binaries ignore the nullable record-only columns.
