-- Rollback: stop grant administration, export pending decisions and their audit records, then
-- drop this table. Existing grants remain valid until expiry or explicit revocation.
CREATE TABLE resilience_entity_access_proposals (
    id UUID PRIMARY KEY,
    person_id VARCHAR(256) NOT NULL CHECK (length(btrim(person_id)) > 0),
    entity_id VARCHAR(256) NOT NULL CHECK (length(btrim(entity_id)) > 0),
    requested_by VARCHAR(256) NOT NULL CHECK (length(btrim(requested_by)) > 0),
    requested_at TIMESTAMPTZ NOT NULL,
    valid_from TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    reason TEXT NOT NULL CHECK (length(btrim(reason)) > 0),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'APPROVED')),
    decided_by VARCHAR(256),
    decided_at TIMESTAMPTZ,
    CHECK (expires_at > valid_from),
    CHECK ((state = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL) OR
           (state = 'APPROVED' AND decided_by IS NOT NULL AND length(btrim(decided_by)) > 0
            AND decided_by <> requested_by AND decided_at IS NOT NULL))
);
