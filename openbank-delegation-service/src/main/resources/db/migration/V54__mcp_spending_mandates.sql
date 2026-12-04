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

-- The binding period total (ADR-0400 D2) filters one grant's APPROVED/EXECUTED proposals by
-- decided_at, under the grant FOR UPDATE lock; create runs the same query as its precheck.
CREATE INDEX idx_payment_proposals_grant_status_decided
    ON delegation_payment_proposals (grant_id, status, decided_at);

-- ADR-0400 D5 + D8: a mandate never outlives its grant, and every mandate change is an outbox
-- event. Whatever path shortens a grant's valid_to, the mandate expiry is clamped in the SAME
-- transaction and the clamp publishes McpSpendingMandateChanged (reason GRANT_EXPIRY_CLAMP) through
-- the same transactional outbox, so the audit trail never misses a change made here. The enforcer
-- also uses min(valid_to, expires_at). The payload mirrors McpSpendingMandateChanged.kt v1; the
-- event-contract test pins the two together.
CREATE FUNCTION mcp_spending_mandate_clamp_to_grant() RETURNS trigger AS $$
DECLARE
    m RECORD;
    occurred TIMESTAMPTZ := statement_timestamp();
    new_event UUID;
BEGIN
    IF NEW.valid_to IS NOT NULL AND NEW.valid_to IS DISTINCT FROM OLD.valid_to THEN
        FOR m IN
            UPDATE mcp_spending_mandates
               SET expires_at = NEW.valid_to, revision = revision + 1, updated_at = occurred
             WHERE grant_id = NEW.id AND (expires_at IS NULL OR expires_at > NEW.valid_to)
         RETURNING id, revision, payee_policy
        LOOP
            new_event := gen_random_uuid();
            -- The id comes from Hibernate's pooled delegation_outbox_seq (V2), never from the
            -- BIGSERIAL default: one nextval reserves a whole block no JVM will ever hand out.
            INSERT INTO delegation_outbox (id, event_id, aggregate_id, event_type, payload, created_at)
            VALUES (
                nextval('delegation_outbox_seq'),
                new_event,
                NEW.id,
                'McpSpendingMandateChanged',
                jsonb_build_object(
                    'eventId', new_event,
                    'eventType', 'McpSpendingMandateChanged',
                    'aggregateType', 'McpSpendingMandate',
                    'version', 1,
                    'aggregateId', NEW.id,
                    'mandateId', m.id,
                    'partyId', NEW.grantor_party_id,
                    'mcpClientId', NEW.grantee_client_id,
                    'revision', m.revision,
                    'payeePolicy', m.payee_policy,
                    'removed', FALSE,
                    'widened', FALSE,
                    'scaConsumed', FALSE,
                    'reason', 'GRANT_EXPIRY_CLAMP',
                    'occurredAt', to_char(occurred AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
                )::text,
                occurred
            );
        END LOOP;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_mcp_spending_mandate_clamp_to_grant
    AFTER UPDATE OF valid_to ON delegation_grants
    FOR EACH ROW EXECUTE FUNCTION mcp_spending_mandate_clamp_to_grant();
