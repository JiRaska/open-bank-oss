-- ADR-0384 D5 / ADR-0139: shadow fraud decisions for payments that started as a customer-MCP
-- proposal. One immutable row per proposal (the idempotency key). No payee identifier and no
-- amount: the amount is reduced to a band and the payee to a new-payee flag before storage.
-- `synthetic` keeps ADR-0252 traffic out of the drift baseline (docs/mcp-channel-shadow.en.md).
-- Rollback: stop calling POST /api/v1/fraud/score/mcp-proposal; the table is evidence and is kept.
CREATE TABLE mcp_proposal_shadow_verdict (
    proposal_id UUID PRIMARY KEY,
    party_id UUID NOT NULL,
    mcp_client_id VARCHAR(128) NOT NULL,
    verdict VARCHAR(16) NOT NULL CHECK (verdict IN ('ALLOW', 'CHALLENGE', 'REVIEW', 'DECLINE')),
    score INT NOT NULL CHECK (score BETWEEN 0 AND 100),
    reasons TEXT NOT NULL,
    amount_band VARCHAR(8) NOT NULL CHECK (amount_band IN ('LOW', 'MEDIUM', 'HIGH')),
    new_payee BOOLEAN,
    model_version VARCHAR(64) NOT NULL,
    synthetic BOOLEAN NOT NULL DEFAULT FALSE,
    assessed_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_mcp_proposal_shadow_verdict_party_time ON mcp_proposal_shadow_verdict (party_id, assessed_at);
CREATE INDEX ix_mcp_proposal_shadow_verdict_time ON mcp_proposal_shadow_verdict (assessed_at);

CREATE FUNCTION reject_mcp_proposal_shadow_verdict_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'mcp proposal shadow verdicts are immutable';
END;
$$;

CREATE TRIGGER trg_mcp_proposal_shadow_verdict_immutable
    BEFORE UPDATE OR DELETE ON mcp_proposal_shadow_verdict
    FOR EACH ROW EXECUTE FUNCTION reject_mcp_proposal_shadow_verdict_mutation();
