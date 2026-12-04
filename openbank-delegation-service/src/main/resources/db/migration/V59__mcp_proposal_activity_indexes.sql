-- Anomaly auto-pause reads (McpProposalActivityStore, ADR-0384 D5 follow-up): "has this party
-- proposed to this creditor before the window" is a point lookup, the per-grant hourly count is a
-- range scan, and key churn counts this party's MCP grants for one client. None reads a whole table.
--
-- Version: V51-V58 are claimed by open PRs in this module (V58 by #18040), so 59 is the next free.
--
-- Lock posture — plain CREATE INDEX, not CONCURRENTLY, following the repo's established pattern
-- (account-service V10, lending-service V28): Flyway runs this at boot, and a CONCURRENTLY build must
-- wait for every open transaction on the table while the service's own pools connect; account-service
-- measured that race being cancelled by lock_timeout and failing the deploy. A plain build holds a
-- SHARE lock that blocks proposal/grant WRITES (not reads) for its duration. Both tables are small
-- today: the customer MCP channel has not opened, so delegation_payment_proposals holds test and
-- synthetic rows only. Kept apart from V56 so it can be made a no-op by building out of band first.
--
-- OPERATIONS — if either table is large when this deploys, build out of band BEFORE the rollout
-- (then this migration is a no-op thanks to IF NOT EXISTS):
--     CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_payment_proposals_party_creditor
--         ON delegation_payment_proposals (party_id, creditor_iban, created_at);
--     CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_payment_proposals_grant_created
--         ON delegation_payment_proposals (grant_id, created_at);
--     CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_delegation_grants_mcp_client_created
--         ON delegation_grants (grantor_party_id, grantee_client_id, created_at)
--         WHERE grantee_type = 'MCP_CLIENT';
-- and verify each is valid afterwards (an interrupted CONCURRENTLY build leaves an INVALID index
-- that IF NOT EXISTS would then silently keep):
--     SELECT c.relname, i.indisvalid FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
--      WHERE c.relname IN ('idx_payment_proposals_party_creditor', 'idx_payment_proposals_grant_created',
--                          'idx_delegation_grants_mcp_client_created');
-- An INVALID one: DROP INDEX CONCURRENTLY, then rebuild.
--
-- Rollback: DROP INDEX IF EXISTS for the three indexes (queries stay correct, only slower).
CREATE INDEX IF NOT EXISTS idx_payment_proposals_party_creditor
    ON delegation_payment_proposals (party_id, creditor_iban, created_at);
CREATE INDEX IF NOT EXISTS idx_payment_proposals_grant_created
    ON delegation_payment_proposals (grant_id, created_at);
CREATE INDEX IF NOT EXISTS idx_delegation_grants_mcp_client_created
    ON delegation_grants (grantor_party_id, grantee_client_id, created_at)
    WHERE grantee_type = 'MCP_CLIENT';
