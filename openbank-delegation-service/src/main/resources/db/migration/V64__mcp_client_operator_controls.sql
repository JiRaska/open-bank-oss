-- ADR-0384 D4: operator controls over the customer MCP channel.
--
-- mcp_client_suspensions: the per-client emergency stop, keyed by the admitted client id (azp). A
--   SUSPENDED row makes delegation-service answer "no grant" for every connection of that client and
--   refuses new connections. Grants themselves are untouched, so lifting restores exactly what existed.
-- mcp_breakglass_reviews: the mandatory post-hoc review a single-actor suspension opens (24h due).
-- mcp_client_action_approvals: four-eyes evidence for UNSUSPEND and BULK_REVOKE, same persisted
--   states as delegation_lifecycle_approvals (PROPOSED | REJECTED | EXECUTED).
-- mcp_connect_requests.revoked_reason_code / revoked_by_kind: why and by which actor class a
--   connection closed, for the lifecycle event and the admin view. No free text.
--
-- Rollback: DROP TABLE mcp_client_action_approvals, mcp_breakglass_reviews, mcp_client_suspensions;
--   DROP INDEX IF EXISTS idx_mcp_connect_requests_client_active;
--   ALTER TABLE mcp_connect_requests DROP COLUMN revoked_reason_code, DROP COLUMN revoked_by_kind
--   (dropping the column also drops mcp_connect_requests_revoked_by_kind_check).
--   WARNING: mcp_client_action_approvals and mcp_breakglass_reviews are four-eyes and break-glass
--   EVIDENCE (who proposed, who decided, who reviewed). Dropping them destroys it. Export both
--   tables (e.g. COPY ... TO a retained location) before any drop, and prefer leaving them in
--   place: older binaries ignore these tables.
--   Dropping loses the suspension state: a client suspended at rollback time becomes reachable again,
--   so lift or re-apply the stop through another control before rolling back.

-- Lock posture: the CREATE TABLEs take no lock on existing data. ADD COLUMN on mcp_connect_requests
-- takes an ACCESS EXCLUSIVE lock for the catalog change only (nullable columns with no default: no
-- rewrite, no scan). The CHECK on revoked_by_kind is added NOT VALID (no scan) and then VALIDATEd,
-- which scans the table under SHARE UPDATE EXCLUSIVE. Flyway runs the whole file as one transaction,
-- so the ACCESS EXCLUSIVE lock from ADD COLUMN is still held during that scan: splitting the steps
-- does not shorten the lock window here. The scan is short because every row has NULL in the new
-- column and the table is small pre-launch. lock_timeout bounds how long the ALTER may queue behind
-- open transactions, so a busy table fails the migration fast instead of stalling every connect
-- request behind it.
SET LOCAL lock_timeout = '5s';

-- The per-client index on mcp_connect_requests (end of file) is a plain CREATE INDEX, not
-- CONCURRENTLY, following the repo's pattern (account-service V10, lending-service V28): Flyway runs at
-- boot and a CONCURRENTLY build waits for every open transaction while the service's own pools
-- connect. A plain build holds a SHARE lock that blocks connect-request WRITES (not reads) for its
-- duration; the table is small pre-launch (test and synthetic ceremonies only).
-- OPERATIONS: if mcp_connect_requests is large when this deploys, pre-build the index out of band
-- BEFORE the rollout. The CREATE INDEX IF NOT EXISTS below is then a no-op:
--     CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_mcp_connect_requests_client_active
--         ON mcp_connect_requests (client_id) WHERE connection_id IS NOT NULL AND revoked_at IS NULL;
--   A CONCURRENTLY build that fails or is cancelled leaves an INVALID index behind, and IF NOT EXISTS
--   would accept it by name. Before the rollout, confirm it is valid:
--     SELECT i.indisvalid FROM pg_index AS i
--     WHERE i.indexrelid = 'idx_mcp_connect_requests_client_active'::regclass;
--   If it returns false, run DROP INDEX CONCURRENTLY idx_mcp_connect_requests_client_active; and
--   build it again. This migration refuses to proceed past an INVALID index (DO block at end of file).

CREATE TABLE mcp_client_suspensions (
    client_id VARCHAR(255) PRIMARY KEY,
    state VARCHAR(16) NOT NULL CHECK (state IN ('ACTIVE', 'SUSPENDED')),
    revision BIGINT NOT NULL CHECK (revision >= 1),
    changed_by VARCHAR(200) NOT NULL,
    reason_code VARCHAR(40) NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE mcp_breakglass_reviews (
    id UUID PRIMARY KEY,
    client_id VARCHAR(255) NOT NULL,
    suspension_revision BIGINT NOT NULL,
    opened_by VARCHAR(200) NOT NULL,
    opened_at TIMESTAMPTZ NOT NULL,
    due_at TIMESTAMPTZ NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('OPEN', 'CONFIRMED', 'DISPUTED')),
    closed_by VARCHAR(200),
    closed_at TIMESTAMPTZ,
    CONSTRAINT mcp_breakglass_review_closed CHECK (
        (state = 'OPEN' AND closed_by IS NULL AND closed_at IS NULL) OR
        (state <> 'OPEN' AND closed_by IS NOT NULL AND closed_at IS NOT NULL AND closed_by <> opened_by)
    )
);

CREATE INDEX idx_mcp_breakglass_reviews_open ON mcp_breakglass_reviews (due_at) WHERE state = 'OPEN';

CREATE TABLE mcp_client_action_approvals (
    id UUID PRIMARY KEY,
    client_id VARCHAR(255) NOT NULL,
    operation VARCHAR(16) NOT NULL CHECK (operation IN ('UNSUSPEND', 'BULK_REVOKE')),
    reason_code VARCHAR(40) NOT NULL,
    request_key VARCHAR(200) NOT NULL,
    proposed_by VARCHAR(200) NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    expected_suspension_revision BIGINT,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PROPOSED', 'REJECTED', 'EXECUTED')),
    decided_by VARCHAR(200),
    decided_at TIMESTAMPTZ,
    decision_reason VARCHAR(500),
    executed_at TIMESTAMPTZ,
    CONSTRAINT mcp_client_action_checker_differs CHECK (decided_by IS NULL OR decided_by <> proposed_by),
    -- X-Request-ID is scoped to its maker: one operator's key never replays another's proposal.
    CONSTRAINT uq_mcp_client_action_request UNIQUE (proposed_by, request_key)
);

CREATE INDEX idx_mcp_client_action_approvals_state ON mcp_client_action_approvals (state, proposed_at);

ALTER TABLE mcp_connect_requests
    ADD COLUMN revoked_reason_code VARCHAR(40),
    ADD COLUMN revoked_by_kind VARCHAR(16);

ALTER TABLE mcp_connect_requests
    ADD CONSTRAINT mcp_connect_requests_revoked_by_kind_check
    CHECK (revoked_by_kind IN ('CUSTOMER', 'OPERATOR', 'SYSTEM')) NOT VALID;

ALTER TABLE mcp_connect_requests VALIDATE CONSTRAINT mcp_connect_requests_revoked_by_kind_check;

-- A pre-built index left INVALID by a failed CONCURRENTLY build would satisfy IF NOT EXISTS below
-- while serving no queries. Fail loudly instead.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_index AS i JOIN pg_class AS c ON c.oid = i.indexrelid
               WHERE c.relname = 'idx_mcp_connect_requests_client_active' AND NOT i.indisvalid) THEN
        RAISE EXCEPTION 'idx_mcp_connect_requests_client_active exists but is INVALID: drop it and rebuild';
    END IF;
END
$$;

CREATE INDEX IF NOT EXISTS idx_mcp_connect_requests_client_active ON mcp_connect_requests (client_id)
    WHERE connection_id IS NOT NULL AND revoked_at IS NULL;
