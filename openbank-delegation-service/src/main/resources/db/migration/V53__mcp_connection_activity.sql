-- #16650: the customer's own view of what a connected MCP client did, and when it last did it.
--
-- mcp_connect_requests gains two nullable columns (existing rows backfill NULL):
--   client_name   display name of the client, captured when the connection's grants are created;
--   last_used_at  COALESCED last tool call: written only when NULL or older than 5 minutes, so a
--                 busy client costs one UPDATE per connection per 5 minutes, not one per call.
--
-- mcp_connection_activity is deliberately minimal (data minimisation, ADR-0118): which grant, which
-- registered tool, which capability, how it ended, when. No arguments, results, account ids, IPs or
-- key thumbprints. Retention is 90 days (McpConnectionActivityRetentionJob) and the rows of an erased
-- party are deleted by the PARTY_ERASED consumer.
--
-- mcp_connection_activity_batches holds each ingest batch's Idempotency-Key for one day, so a
-- replayed batch is stored once.
--
-- Rollback: drop both tables and the two columns. Nothing else reads them; the connection list
-- simply returns null for both optional fields again.
ALTER TABLE mcp_connect_requests
    ADD COLUMN client_name VARCHAR(80),
    ADD COLUMN last_used_at TIMESTAMPTZ;

CREATE TABLE mcp_connection_activity (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    connection_id UUID NOT NULL REFERENCES mcp_connect_requests (connection_id) ON DELETE CASCADE,
    grant_id UUID,
    tool VARCHAR(64) NOT NULL CHECK (tool ~ '^[a-z][a-z0-9_]{0,63}$'),
    capability VARCHAR(64) NOT NULL CHECK (capability ~ '^[A-Z][A-Z0-9_]{0,63}$'),
    outcome VARCHAR(8) NOT NULL CHECK (outcome IN ('ALLOWED', 'DENIED', 'FAILED', 'PROPOSED')),
    occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_mcp_connection_activity_page
    ON mcp_connection_activity (connection_id, occurred_at DESC, id DESC);
CREATE INDEX idx_mcp_connection_activity_retention ON mcp_connection_activity (occurred_at);

CREATE TABLE mcp_connection_activity_batches (
    batch_key UUID PRIMARY KEY,
    received_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp()
);
CREATE INDEX idx_mcp_connection_activity_batches_received ON mcp_connection_activity_batches (received_at);
