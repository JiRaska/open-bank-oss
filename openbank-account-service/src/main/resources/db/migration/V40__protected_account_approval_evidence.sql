-- Bind maker-checker approval to the exact legal-evidence snapshot, not only its intake status.
-- Rollback: stop account-service approval/resume writers before rolling back the code. Keep this
-- column and every protected-account request as legal evidence; never delete requests or accounts.
-- Existing PENDING/OPENING/ESTABLISHED rows remain valid. An existing OPENING row without a version
-- fails closed on resume and requires operational review rather than automatic establishment.
ALTER TABLE protected_account_requests
    ADD COLUMN court_notice_approval_evidence_version VARCHAR(80);
