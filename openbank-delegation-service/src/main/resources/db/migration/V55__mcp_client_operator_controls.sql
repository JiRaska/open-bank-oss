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
--   ALTER TABLE mcp_connect_requests DROP COLUMN revoked_reason_code, DROP COLUMN revoked_by_kind.
--   Dropping loses the suspension state: a client suspended at rollback time becomes reachable again,
--   so lift or re-apply the stop through another control before rolling back.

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
    request_key VARCHAR(200) NOT NULL UNIQUE,
    proposed_by VARCHAR(200) NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    expected_suspension_revision BIGINT,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PROPOSED', 'REJECTED', 'EXECUTED')),
    decided_by VARCHAR(200),
    decided_at TIMESTAMPTZ,
    decision_reason VARCHAR(500),
    executed_at TIMESTAMPTZ,
    CONSTRAINT mcp_client_action_checker_differs CHECK (decided_by IS NULL OR decided_by <> proposed_by)
);

CREATE INDEX idx_mcp_client_action_approvals_state ON mcp_client_action_approvals (state, proposed_at);

ALTER TABLE mcp_connect_requests
    ADD COLUMN revoked_reason_code VARCHAR(40),
    ADD COLUMN revoked_by_kind VARCHAR(16) CHECK (revoked_by_kind IN ('CUSTOMER', 'OPERATOR', 'SYSTEM'));

CREATE INDEX idx_mcp_connect_requests_client_active ON mcp_connect_requests (client_id)
    WHERE connection_id IS NOT NULL AND revoked_at IS NULL;
