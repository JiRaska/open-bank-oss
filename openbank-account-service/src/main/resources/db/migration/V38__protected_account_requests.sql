-- Czech protected account (chráněný účet, o.s.ř. §304c–§304e): request, court-notice gate,
-- establishment and deadline escalation. One row per debtor request.
--
-- Deliberately NO unique index on party_id among established rows: §304c(1)/§304e(1) say the
-- bank establishes even when the debtor already holds a protected account and notifies the
-- courts instead of refusing. account_id IS unique — one account cannot carry two designations.
--
-- Rollback: additive table, no existing data touched. To roll back, stop the writers (remove the
-- ProtectedAccountResource / ProtectedAccountDeadlineSweep deployment) and keep the table for
-- evidence; dropping it destroys the statutory-deadline record and must not be done once any
-- production request exists.
CREATE TABLE protected_account_requests (
    id                     UUID PRIMARY KEY,
    party_id               UUID        NOT NULL,
    requested_on           DATE        NOT NULL,
    due_by                 DATE        NOT NULL,
    operational_due_by     DATE        NOT NULL,
    status                 VARCHAR(32) NOT NULL,
    court_notice_reference VARCHAR(128),
    court_notice_received_on DATE,
    court_notice_designated_account_id UUID,
    court_notice_recorded_by VARCHAR(255),
    court_notice_source_message_id VARCHAR(128),
    enforcement_exception_applied BOOLEAN NOT NULL DEFAULT FALSE,
    account_id             UUID REFERENCES accounts (id),
    established_on         DATE,
    duplicate_of_account_id UUID,
    courts_notify_by       DATE,
    escalation_reason      VARCHAR(32),
    escalated_at           TIMESTAMPTZ,
    created_at             TIMESTAMPTZ NOT NULL,
    proposed_account_id    UUID REFERENCES accounts (id),
    proposed_by            VARCHAR(255),
    approved_by            VARCHAR(255),
    version                BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT chk_protected_account_status
        CHECK (status IN ('AWAITING_COURT_NOTICE', 'READY', 'PENDING_APPROVAL', 'ESTABLISHED')),
    CONSTRAINT chk_protected_account_notice_whole
        CHECK (num_nonnulls(court_notice_reference, court_notice_received_on, court_notice_recorded_by,
                            court_notice_source_message_id) IN (0, 4)),
    CONSTRAINT chk_protected_account_notice_for_status
        CHECK (status = 'AWAITING_COURT_NOTICE' OR court_notice_reference IS NOT NULL),
    CONSTRAINT chk_protected_account_established
        CHECK ((status = 'ESTABLISHED') = (account_id IS NOT NULL AND established_on IS NOT NULL)),
    -- Four-eyes, enforced again at the database: a pending or established designation names
    -- its maker, an established one its checker, and they are never the same identity.
    CONSTRAINT chk_protected_account_maker
        CHECK (status NOT IN ('PENDING_APPROVAL', 'ESTABLISHED')
               OR (proposed_account_id IS NOT NULL AND proposed_by IS NOT NULL)),
    CONSTRAINT chk_protected_account_checker
        CHECK (status <> 'ESTABLISHED' OR (approved_by IS NOT NULL AND approved_by <> proposed_by
                                           AND approved_by <> court_notice_recorded_by)),
    CONSTRAINT chk_protected_account_recorder_not_maker
        CHECK (proposed_by IS NULL OR proposed_by <> court_notice_recorded_by),
    CONSTRAINT chk_protected_account_exception_designated
        CHECK (NOT enforcement_exception_applied OR court_notice_designated_account_id = account_id),
    CONSTRAINT chk_protected_account_escalation_whole
        CHECK (num_nonnulls(escalation_reason, escalated_at) IN (0, 2)),
    CONSTRAINT chk_protected_account_due
        CHECK (due_by > requested_on AND operational_due_by >= due_by)
);

CREATE UNIQUE INDEX uq_protected_account_requests_account ON protected_account_requests (account_id)
    WHERE account_id IS NOT NULL;
CREATE UNIQUE INDEX uq_protected_account_requests_proposed ON protected_account_requests (proposed_account_id)
    WHERE status = 'PENDING_APPROVAL';
CREATE INDEX idx_protected_account_requests_party ON protected_account_requests (party_id, status);
CREATE INDEX idx_protected_account_requests_open ON protected_account_requests (due_by)
    WHERE status <> 'ESTABLISHED' AND escalated_at IS NULL;
