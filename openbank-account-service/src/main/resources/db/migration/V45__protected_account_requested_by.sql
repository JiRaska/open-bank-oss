-- Preserve the authenticated staff member who filed a protected-account request. Existing rows
-- remain valid with NULL because their filer cannot be reconstructed after idempotency TTL expiry;
-- every new aggregate requires a nonblank requestedBy and emits it in ProtectedAccountRequested v1.
-- Rollback: stop request-filing writers before rolling back the code. Keep this additive nullable
-- column and every row as filing evidence; never discard a recorded filer identity.
ALTER TABLE protected_account_requests
    ADD COLUMN requested_by VARCHAR(255),
    ADD CONSTRAINT chk_protected_account_requested_by_nonblank CHECK (
        requested_by IS NULL OR btrim(requested_by) <> '');
