-- ADR-0384 D4: per-client reads of mcp_connect_requests (operator client aggregates, bulk revoke,
-- the kill switch's activation check). Kept apart from V55 so it can be built out of band.
--
-- Version: V51-V59 are claimed by open PRs in this module, so 60 is the next free.
--
-- Lock posture: plain CREATE INDEX, not CONCURRENTLY, following the repo's established pattern
-- (account-service V10, lending-service V28). Flyway runs this at boot, and a CONCURRENTLY build waits
-- for every open transaction on the table while the service's own pools connect. A plain build holds a
-- SHARE lock that blocks connect-request WRITES (not reads) for its duration; lock_timeout bounds the
-- wait to acquire it. The table is small: the customer MCP channel has not opened, so it holds test
-- and synthetic ceremonies only.
--
-- OPERATIONS: if mcp_connect_requests is large when this deploys, build the index out of band BEFORE
-- the rollout; this migration is then a no-op thanks to IF NOT EXISTS:
--     CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_mcp_connect_requests_client_active
--         ON mcp_connect_requests (client_id) WHERE connection_id IS NOT NULL AND revoked_at IS NULL;
--
-- Rollback: DROP INDEX IF EXISTS idx_mcp_connect_requests_client_active;
SET LOCAL lock_timeout = '5s';

CREATE INDEX IF NOT EXISTS idx_mcp_connect_requests_client_active ON mcp_connect_requests (client_id)
    WHERE connection_id IS NOT NULL AND revoked_at IS NULL;
