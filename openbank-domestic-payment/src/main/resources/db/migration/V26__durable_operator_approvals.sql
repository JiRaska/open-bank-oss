-- Domestic payment operator approvals, including request binding and original expiry.
-- Rollback: retain this table. Quiesce governed requests and drain or expire approvals before
-- changing writers, including any live approved but unclaimed records. Never revive a Redis approval that was already claimed in Postgres.
-- Locking: lock_timeout bounds the ACCESS EXCLUSIVE wait of the outbox ADD COLUMN below (nullable, no
-- default: catalogue-only). On timeout the whole migration rolls back and the next start retries it.
SET LOCAL lock_timeout = '5s';

CREATE TABLE domestic_operator_approvals (
    id UUID PRIMARY KEY,
    action TEXT NOT NULL,
    resource_id TEXT,
    maker_id TEXT NOT NULL,
    maker_actor_kind VARCHAR(32) NOT NULL
        CHECK (maker_actor_kind IN ('HUMAN', 'AI_AGENT', 'SERVICE_ACCOUNT', 'CUSTOMER_PARTY', 'UNKNOWN')),
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXECUTED')),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    decided_by TEXT,
    decided_at TIMESTAMPTZ,
    claimed_at TIMESTAMPTZ,
    request_fingerprint VARCHAR(64),
    summary VARCHAR(1024),
    CHECK (expires_at > created_at),
    CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
        OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL AND decided_by <> maker_id)),
    CHECK ((status = 'EXECUTED') = (claimed_at IS NOT NULL))
);

CREATE INDEX idx_domestic_operator_approvals_pending ON domestic_operator_approvals (expires_at, created_at, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_domestic_operator_approvals_maker_pending ON domestic_operator_approvals (action, maker_id, expires_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_domestic_operator_approvals_retention ON domestic_operator_approvals (expires_at, id);

-- The four-eyes approval a status change spent, written in the transaction of the change itself. Null
-- for every change made without one, which includes every transition by the payment workflow. Never
-- published. Rollback: keep the nullable column; earlier images ignore it.
ALTER TABLE domestic_payment_outbox ADD COLUMN consumed_approval_id UUID;
