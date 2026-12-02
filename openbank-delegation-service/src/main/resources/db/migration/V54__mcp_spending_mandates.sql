-- ADR-0400 D1: one customer spending mandate per propose-capable MCP_CLIENT grant.
-- Listed payee IBANs stay in this table only; events carry the policy kind, never the IBANs.
-- Rollback: stop writers (openbank.delegation.mcp-mandate.required=false), then drop both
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
