-- Czech protected account (chráněný účet, o.s.ř. §304c–§304e): the debtor's request, the court's
-- §304d(3) notice, maker-checker opening of a NEW fee-free account, reject / withdraw, and
-- deadline escalation. One row per debtor request.
--
-- Deliberately NO uniqueness on party_id among established rows: §304c(1)/§304e(1) — the bank
-- opens even when the debtor already holds a protected account and notifies the courts instead.
-- account_id IS unique — one opened account belongs to one request.
--
-- Rollback: additive table, no existing data touched. To roll back, stop the writers (remove the
-- ProtectedAccountResource / ProtectedAccountDeadlineSweep deployment) and keep the table: it is
-- the statutory-deadline evidence and must not be dropped once any production request exists.
CREATE TABLE protected_account_requests (
    id                                UUID PRIMARY KEY,
    party_id                          UUID         NOT NULL,
    debtor_legal_name                 VARCHAR(255) NOT NULL,
    declared_no_other_protected_account BOOLEAN    NOT NULL,
    -- §304c(4): the debtor-named enforced account at this bank (required when there are several).
    debtor_enforced_account_id        UUID REFERENCES accounts (id),
    requested_on                      DATE         NOT NULL,
    due_by                            DATE         NOT NULL,
    operational_due_by                DATE         NOT NULL,
    status                            VARCHAR(32)  NOT NULL,
    court_notice_reference            VARCHAR(128),
    court_notice_received_on          DATE,
    court_notice_payer_account        VARCHAR(128),
    court_notice_enforced_account     VARCHAR(128),
    court_notice_recorded_by          VARCHAR(255),
    court_notice_source_message_id    VARCHAR(128),
    court_notice_verification         VARCHAR(16),
    proposed_by                       VARCHAR(255),
    approved_by                       VARCHAR(255),
    rejected_by                       VARCHAR(255),
    rejection_reason                  VARCHAR(500),
    rejected_at                       TIMESTAMPTZ,
    withdrawal_requested_by           VARCHAR(255),
    withdrawal_reason                 VARCHAR(500),
    withdrawal_document_ref           VARCHAR(128),
    withdrawal_requested_at           TIMESTAMPTZ,
    withdrawal_confirmed_by           VARCHAR(255),
    withdrawn_at                      TIMESTAMPTZ,
    opened_account_id                 UUID REFERENCES accounts (id),
    account_id                        UUID REFERENCES accounts (id),
    established_on                    DATE,
    duplicate_of_account_id           UUID,
    duplicate_discovered_at           TIMESTAMPTZ,
    courts_notify_by                  DATE,
    escalation_reason                 VARCHAR(32),
    escalated_at                      TIMESTAMPTZ,
    created_at                        TIMESTAMPTZ  NOT NULL,
    version                           BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT chk_protected_account_status CHECK (status IN (
        'AWAITING_COURT_NOTICE', 'READY', 'PENDING_APPROVAL', 'OPENING', 'ESTABLISHED', 'WITHDRAWN')),
    CONSTRAINT chk_protected_account_declaration CHECK (declared_no_other_protected_account),
    CONSTRAINT chk_protected_account_notice_whole CHECK (num_nonnulls(
        court_notice_reference, court_notice_received_on, court_notice_payer_account,
        court_notice_enforced_account, court_notice_recorded_by, court_notice_source_message_id,
        court_notice_verification) IN (0, 7)),
    CONSTRAINT chk_protected_account_verification CHECK (
        court_notice_verification IS NULL OR court_notice_verification IN ('VERIFIED', 'UNVERIFIED')),
    CONSTRAINT chk_protected_account_notice_for_status CHECK (
        status IN ('AWAITING_COURT_NOTICE', 'WITHDRAWN') OR court_notice_reference IS NOT NULL),
    -- Three identities, enforced again at the database: recorder, maker and checker differ.
    CONSTRAINT chk_protected_account_maker CHECK (
        status NOT IN ('PENDING_APPROVAL', 'OPENING', 'ESTABLISHED')
        OR (proposed_by IS NOT NULL AND proposed_by <> court_notice_recorded_by)),
    CONSTRAINT chk_protected_account_checker CHECK (
        status NOT IN ('OPENING', 'ESTABLISHED')
        OR (approved_by IS NOT NULL AND approved_by <> proposed_by AND approved_by <> court_notice_recorded_by)),
    CONSTRAINT chk_protected_account_established CHECK (
        (status = 'ESTABLISHED') = (account_id IS NOT NULL AND established_on IS NOT NULL)),
    CONSTRAINT chk_protected_account_rejection_whole CHECK (num_nonnulls(rejected_by, rejection_reason, rejected_at) IN (0, 3)),
    CONSTRAINT chk_protected_account_withdrawal_pending CHECK (num_nonnulls(
        withdrawal_requested_by, withdrawal_reason, withdrawal_document_ref, withdrawal_requested_at) IN (0, 4)),
    -- Withdrawal is four-eyes: confirmed by a second identity, never the proposer or recorder.
    CONSTRAINT chk_protected_account_withdrawal CHECK (
        (status = 'WITHDRAWN') = (withdrawal_confirmed_by IS NOT NULL AND withdrawn_at IS NOT NULL)),
    CONSTRAINT chk_protected_account_withdrawal_identities CHECK (
        withdrawal_requested_by IS NULL OR (
            withdrawal_requested_by IS DISTINCT FROM proposed_by
            AND withdrawal_requested_by IS DISTINCT FROM court_notice_recorded_by
            AND (withdrawal_confirmed_by IS NULL OR (
                withdrawal_confirmed_by <> withdrawal_requested_by
                AND withdrawal_confirmed_by IS DISTINCT FROM proposed_by
                AND withdrawal_confirmed_by IS DISTINCT FROM court_notice_recorded_by)))),
    CONSTRAINT chk_protected_account_opened CHECK (
        account_id IS NULL OR account_id = opened_account_id),
    CONSTRAINT chk_protected_account_duplicate_whole CHECK (
        num_nonnulls(duplicate_of_account_id, duplicate_discovered_at, courts_notify_by) IN (0, 3)),
    CONSTRAINT chk_protected_account_escalation_whole CHECK (num_nonnulls(escalation_reason, escalated_at) IN (0, 2)),
    CONSTRAINT chk_protected_account_due CHECK (due_by > requested_on AND operational_due_by >= due_by)
);

CREATE UNIQUE INDEX uq_protected_account_requests_account ON protected_account_requests (account_id)
    WHERE account_id IS NOT NULL;
-- One inbound court message backs exactly one request: the same notice cannot be replayed onto
-- another debtor's request.
CREATE UNIQUE INDEX uq_protected_account_requests_source_message
    ON protected_account_requests (court_notice_source_message_id)
    WHERE court_notice_source_message_id IS NOT NULL;
CREATE INDEX idx_protected_account_requests_party ON protected_account_requests (party_id, status);
CREATE INDEX idx_protected_account_requests_overdue ON protected_account_requests (operational_due_by)
    WHERE status NOT IN ('ESTABLISHED', 'WITHDRAWN') AND escalated_at IS NULL;
