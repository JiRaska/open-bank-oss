-- Rollback: stop new review commands and retain this table, the decision trail and revision column.
-- Rolling back to a writer that skips review would invalidate outstanding proposals and their baseline.
-- Existing approved limits are revision one. An absent limit is represented by revision zero in proposals.
ALTER TABLE factoring_debtor_limits ADD COLUMN version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0);

CREATE TABLE factoring_debtor_limit_reviews (
    id VARCHAR(36) PRIMARY KEY,
    debtor_ico VARCHAR(8) NOT NULL CHECK (debtor_ico ~ '^[0-9]{8}$'),
    proposed_limit NUMERIC(19,2) NOT NULL CHECK (proposed_limit > 0),
    baseline_limit NUMERIC(19,2),
    baseline_version BIGINT NOT NULL,
    proposed_by VARCHAR(128) NOT NULL,
    proposer_person_id VARCHAR(128) NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > proposed_at),
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED')),
    decided_by VARCHAR(128),
    decider_person_id VARCHAR(128),
    decided_at TIMESTAMPTZ,
    reason VARCHAR(500),
    CHECK ((baseline_version = 0 AND baseline_limit IS NULL)
        OR (baseline_version > 0 AND baseline_limit IS NOT NULL AND baseline_limit > 0)),
    CHECK (btrim(proposed_by) <> '' AND btrim(proposer_person_id) <> ''),
    CHECK ((status = 'PENDING' AND decided_by IS NULL AND decider_person_id IS NULL
            AND decided_at IS NULL AND reason IS NULL)
        OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_by <> proposed_by
            AND decider_person_id IS NOT NULL AND decider_person_id <> proposer_person_id
            AND decided_at IS NOT NULL AND decided_at >= proposed_at AND decided_at < expires_at
            AND reason IS NOT NULL AND btrim(reason) <> ''))
);
CREATE INDEX factoring_limit_reviews_pending ON factoring_debtor_limit_reviews (proposed_at, id)
    WHERE status = 'PENDING';
