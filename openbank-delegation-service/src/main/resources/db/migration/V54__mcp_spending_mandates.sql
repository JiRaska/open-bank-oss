-- ADR-0400 D1: one customer spending mandate per propose-capable MCP_CLIENT grant.
-- Listed payee IBANs stay in this table only; events carry the policy kind, never the IBANs.
-- Rollback: stop writers (openbank.delegation.mcp-mandate.required=false), then drop the clamp
-- trigger and its function, then both
-- tables and the index in a forward migration. No other table references them.
CREATE TABLE mcp_spending_mandates (
    id              UUID          PRIMARY KEY,
    grant_id        UUID          NOT NULL UNIQUE REFERENCES delegation_grants (id),
    currency        CHAR(3)       NOT NULL CHECK (currency IN ('CZK', 'EUR')),
    max_per_payment NUMERIC(19, 2) CHECK (max_per_payment > 0),
    max_per_period  NUMERIC(19, 2) CHECK (max_per_period > 0),
    period_seconds  BIGINT        CHECK (period_seconds BETWEEN 86400 AND 2678400),
    payee_policy    VARCHAR(16)   NOT NULL CHECK (payee_policy IN ('LISTED_PAYEES', 'KNOWN_PAYEES', 'ANY_PAYEE')),
    expires_at      TIMESTAMPTZ,
    revision        BIGINT        NOT NULL DEFAULT 0 CHECK (revision >= 0),
    updated_at      TIMESTAMPTZ   NOT NULL,
    CONSTRAINT chk_mandate_period_pair CHECK ((max_per_period IS NULL) = (period_seconds IS NULL))
);

CREATE TABLE mcp_spending_mandate_payees (
    mandate_id UUID        NOT NULL REFERENCES mcp_spending_mandates (id) ON DELETE CASCADE,
    iban       VARCHAR(34) NOT NULL,
    PRIMARY KEY (mandate_id, iban)
);

-- The period total is a sum over one grant's recent proposals.
CREATE INDEX idx_payment_proposals_grant_created ON delegation_payment_proposals (grant_id, created_at);

-- ADR-0400 D5: a mandate never outlives its grant. Whatever path shortens a grant's valid_to, the
-- mandate expiry is clamped in the SAME transaction (the enforcer also uses min(valid_to, expires_at)).
CREATE FUNCTION mcp_spending_mandate_clamp_to_grant() RETURNS trigger AS $$
BEGIN
    IF NEW.valid_to IS NOT NULL AND NEW.valid_to IS DISTINCT FROM OLD.valid_to THEN
        UPDATE mcp_spending_mandates
           SET expires_at = NEW.valid_to, revision = revision + 1, updated_at = statement_timestamp()
         WHERE grant_id = NEW.id AND (expires_at IS NULL OR expires_at > NEW.valid_to);
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_mcp_spending_mandate_clamp_to_grant
    AFTER UPDATE OF valid_to ON delegation_grants
    FOR EACH ROW EXECUTE FUNCTION mcp_spending_mandate_clamp_to_grant();
