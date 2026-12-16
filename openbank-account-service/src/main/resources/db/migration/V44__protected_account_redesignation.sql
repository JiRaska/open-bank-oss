-- o.s.ř. §304c(4): re-designation of the enforced (source) account of an established protected
-- account. The bank calls on the debtor to designate a new account at this bank by a deadline;
-- one identity records the debtor's signed designation and a DIFFERENT identity (never the
-- caller nor the recorder) confirms it, only then does debtor_enforced_account_id switch.
-- Only the CURRENT cycle lives on the row; every cycle is also in the account outbox events.
--
-- Rollback: additive nullable columns and CHECKs only; existing rows stay valid (all NULL). To roll
-- back, stop the re-designation writers (revert the ProtectedAccountResource endpoints) and keep
-- the columns: a recorded call, designation or confirmation is statutory-deadline evidence and
-- must not be dropped once any production cycle exists.
ALTER TABLE protected_account_requests
    ADD COLUMN redesignation_status              VARCHAR(16),
    ADD COLUMN redesignation_requested_by        VARCHAR(255),
    ADD COLUMN redesignation_requested_on        DATE,
    ADD COLUMN redesignation_letter_ref          VARCHAR(128),
    ADD COLUMN redesignation_due_by              DATE,
    ADD COLUMN redesignation_deadline_basis      VARCHAR(255),
    ADD COLUMN redesignation_requested_at        TIMESTAMPTZ,
    ADD COLUMN redesignation_account_id          UUID REFERENCES accounts (id),
    ADD COLUMN redesignation_designated_by       VARCHAR(255),
    ADD COLUMN redesignation_document_ref        VARCHAR(128),
    ADD COLUMN redesignation_designated_at       TIMESTAMPTZ,
    ADD COLUMN redesignation_rejected_by         VARCHAR(255),
    ADD COLUMN redesignation_rejection_reason    VARCHAR(500),
    ADD COLUMN redesignation_rejected_at         TIMESTAMPTZ,
    ADD COLUMN redesignation_confirmed_by        VARCHAR(255),
    ADD COLUMN redesignation_previous_account_id UUID,
    ADD COLUMN redesignation_completed_on        DATE,
    ADD COLUMN redesignation_completed_at        TIMESTAMPTZ,
    ADD COLUMN redesignation_escalated_at        TIMESTAMPTZ,
    ADD CONSTRAINT chk_protected_account_redesignation_status CHECK (
        redesignation_status IS NULL OR redesignation_status IN ('REQUESTED', 'DESIGNATED', 'COMPLETED')),
    -- A re-designation exists only on an established protected account.
    ADD CONSTRAINT chk_protected_account_redesignation_established CHECK (
        redesignation_status IS NULL OR status = 'ESTABLISHED'),
    ADD CONSTRAINT chk_protected_account_redesignation_call_whole CHECK (num_nonnulls(
        redesignation_status, redesignation_requested_by, redesignation_requested_on, redesignation_letter_ref,
        redesignation_due_by, redesignation_deadline_basis, redesignation_requested_at) IN (0, 7)),
    ADD CONSTRAINT chk_protected_account_redesignation_due CHECK (
        redesignation_due_by IS NULL OR redesignation_due_by > redesignation_requested_on),
    ADD CONSTRAINT chk_protected_account_redesignation_designation_whole CHECK (num_nonnulls(
        redesignation_account_id, redesignation_designated_by, redesignation_document_ref,
        redesignation_designated_at) IN (0, 4)),
    ADD CONSTRAINT chk_protected_account_redesignation_designated CHECK (
        (redesignation_status IN ('DESIGNATED', 'COMPLETED')) = (redesignation_account_id IS NOT NULL)),
    ADD CONSTRAINT chk_protected_account_redesignation_completed CHECK (
        (redesignation_status = 'COMPLETED') = (redesignation_confirmed_by IS NOT NULL
            AND redesignation_completed_on IS NOT NULL AND redesignation_completed_at IS NOT NULL)),
    ADD CONSTRAINT chk_protected_account_redesignation_applied CHECK (
        redesignation_status IS DISTINCT FROM 'COMPLETED'
        OR debtor_enforced_account_id = redesignation_account_id),
    -- Four-eyes again at the database: the confirmer is neither the recorder nor the caller.
    ADD CONSTRAINT chk_protected_account_redesignation_confirmer CHECK (
        redesignation_confirmed_by IS NULL OR (
            redesignation_confirmed_by <> redesignation_designated_by
            AND redesignation_confirmed_by <> redesignation_requested_by)),
    ADD CONSTRAINT chk_protected_account_redesignation_rejection_whole CHECK (num_nonnulls(
        redesignation_rejected_by, redesignation_rejection_reason, redesignation_rejected_at) IN (0, 3)),
    -- References and identities are evidence: never blank (the domain refuses them too).
    ADD CONSTRAINT chk_protected_account_redesignation_nonblank CHECK (
        (redesignation_letter_ref IS NULL OR btrim(redesignation_letter_ref) <> '')
        AND (redesignation_document_ref IS NULL OR btrim(redesignation_document_ref) <> '')
        AND (redesignation_requested_by IS NULL OR btrim(redesignation_requested_by) <> '')
        AND (redesignation_designated_by IS NULL OR btrim(redesignation_designated_by) <> '')),
    -- The protected account itself can never become its own source account.
    ADD CONSTRAINT chk_protected_account_redesignation_not_self CHECK (
        redesignation_account_id IS NULL OR redesignation_account_id IS DISTINCT FROM account_id);

CREATE INDEX idx_protected_account_requests_redesignation_overdue
    ON protected_account_requests (redesignation_due_by)
    WHERE redesignation_status IN ('REQUESTED', 'DESIGNATED') AND redesignation_escalated_at IS NULL;
CREATE INDEX idx_protected_account_requests_created ON protected_account_requests (created_at DESC, id);
