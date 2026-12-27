-- #15016: payments initiated by third parties. The row is written before the PSU is asked, so a repeated
-- request finds it, and the PSU's approval and the order sent to the payment service are both about it.
-- Rollback: stop initiation, let every AWAITING_PSU and APPROVED row finish, export payment_initiation_audit
-- to the evidence archive, then DROP the three tables, payment_event_outbox_seq and FUNCTIONs payment_initiation_record, payment_audit_is_final.
-- Dropping it earlier loses which approved payments were already sent.
CREATE TABLE payment_initiation (
    id                 UUID PRIMARY KEY,
    tpp_id             VARCHAR(255) NOT NULL,
    product            VARCHAR(32)  NOT NULL,
    request_id         VARCHAR(128) NOT NULL,
    instruction        TEXT         NOT NULL,
    instruction_sha256 CHAR(64)     NOT NULL,
    payer_account_id   UUID         NOT NULL,
    payer_party_id     VARCHAR(64)  NOT NULL,
    payer_name         VARCHAR(255) NOT NULL,
    state              VARCHAR(16)  NOT NULL
        CHECK (state IN ('AWAITING_PSU', 'APPROVED', 'SUBMITTED', 'REJECTED')),
    consent_id         VARCHAR(64),
    challenge_id       UUID,
    rail_payment_id    UUID,
    claim_token        UUID,
    claimed_until      TIMESTAMPTZ,
    approved_at        TIMESTAMPTZ,
    sent_at            TIMESTAMPTZ,
    touched_at         TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp(),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tpp_id, product, request_id),
    CHECK ((state = 'SUBMITTED') = (rail_payment_id IS NOT NULL)),
    CHECK (state <> 'APPROVED' OR approved_at IS NOT NULL)
);

CREATE INDEX idx_payment_initiation_unfinished ON payment_initiation (touched_at)
    WHERE state IN ('AWAITING_PSU', 'APPROVED');
CREATE INDEX idx_payment_initiation_limit ON payment_initiation (tpp_id, payer_party_id, created_at);

-- The audit trail: who asked, under which consent, which approval, and what became of it. Written by the
-- database in the same transaction as the change itself, so no code path can move a payment unrecorded.
CREATE TABLE payment_initiation_audit (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    initiation_id   UUID         NOT NULL,
    tpp_id          VARCHAR(255) NOT NULL,
    consent_id      VARCHAR(64),
    challenge_id    UUID,
    state           VARCHAR(16)  NOT NULL,
    rail_payment_id UUID,
    recorded_at     TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX idx_payment_initiation_audit ON payment_initiation_audit (initiation_id, id);

CREATE FUNCTION payment_initiation_record() RETURNS trigger AS $$
BEGIN
    INSERT INTO payment_initiation_audit (initiation_id, tpp_id, consent_id, challenge_id, state, rail_payment_id)
    VALUES (NEW.id, NEW.tpp_id, NEW.consent_id, NEW.challenge_id, NEW.state, NEW.rail_payment_id);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_payment_initiation_created AFTER INSERT ON payment_initiation
    FOR EACH ROW EXECUTE FUNCTION payment_initiation_record();

CREATE TRIGGER trg_payment_initiation_changed AFTER UPDATE ON payment_initiation
    FOR EACH ROW WHEN ((OLD.state, OLD.challenge_id) IS DISTINCT FROM (NEW.state, NEW.challenge_id))
    EXECUTE FUNCTION payment_initiation_record();

CREATE FUNCTION payment_audit_is_final() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'the payment audit trail is append-only' USING ERRCODE = 'check_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_payment_initiation_audit_final BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_initiation_audit
    FOR EACH STATEMENT EXECUTE FUNCTION payment_audit_is_final();

-- The same steps on their way to audit-service (kernel outbox v2, ADR-0327), written by the statement that
-- makes the change. Rows leave after they are sent; payment_initiation_audit above stays.
CREATE SEQUENCE payment_event_outbox_seq INCREMENT BY 50;

CREATE TABLE payment_event_outbox (
    id              BIGINT PRIMARY KEY DEFAULT nextval('payment_event_outbox_seq'),
    event_id        UUID         NOT NULL UNIQUE,
    aggregate_id    UUID         NOT NULL,
    event_type      VARCHAR(128) NOT NULL,
    payload         TEXT         NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    attempt_count   INTEGER      NOT NULL DEFAULT 0,
    sent_at         TIMESTAMPTZ,
    last_error      TEXT,
    synthetic       BOOLEAN      NOT NULL DEFAULT FALSE,
    claimed_at      TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp()
        CONSTRAINT payment_event_outbox_created_at_plausible CHECK (created_at >= TIMESTAMPTZ '2020-01-01'),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_payment_event_outbox_claim ON payment_event_outbox (created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
CREATE INDEX ix_payment_event_outbox_inflight_aggregate ON payment_event_outbox (aggregate_id, created_at, id)
    WHERE status IN ('PENDING', 'FAILED', 'DISPATCHING');
