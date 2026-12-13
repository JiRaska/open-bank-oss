-- ADR-0392: preserve the classification established when the claim is created.
-- Existing claims are left NULL because the original request is no longer available.
-- Rollback: quiesce manual and scheduled capitalization and claim recovery.
-- Older binaries ignore claimed_synthetic. Reconcile every outstanding synthetic
-- claim, including claims with no Ledger journal, before downgrading any replica.
-- Keep this column and its evidence through the application rollback.
ALTER TABLE interest_accruals ADD COLUMN claimed_synthetic BOOLEAN;
