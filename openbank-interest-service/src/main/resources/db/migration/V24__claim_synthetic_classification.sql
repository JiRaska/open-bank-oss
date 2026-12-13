-- ADR-0392: preserve the classification established when the claim is created.
-- Existing claims are left NULL because the original request is no longer available.
-- Rollback: roll back the application first. Keep this additive column until no
-- outstanding synthetic claim depends on it. It can then be safely dropped.
ALTER TABLE interest_accruals ADD COLUMN claimed_synthetic BOOLEAN;
