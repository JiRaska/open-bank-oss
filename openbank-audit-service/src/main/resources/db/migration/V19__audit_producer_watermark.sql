-- ADR-0406 D4: independent monotonic commitment head maintained by audit-service.
-- audit_producer_commitment keeps every accepted link, so a late redelivery of an older one can be
-- told apart from a forged one.
-- Rollback: DROP TABLE audit_producer_commitment, audit_producer_watermark;
-- DROP FUNCTION audit_producer_commitment_append_only(); legal-process V14 outbox rows remain for replay.
CREATE TABLE audit_producer_watermark (
    producer VARCHAR(64) PRIMARY KEY,
    seq BIGINT NOT NULL CHECK (seq > 0),
    hash CHAR(64) NOT NULL CHECK (hash ~ '^[0-9a-f]{64}$'),
    event_id UUID NOT NULL UNIQUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE audit_producer_commitment (
    producer VARCHAR(64) NOT NULL,
    seq BIGINT NOT NULL CHECK (seq > 0),
    previous_hash CHAR(64) NOT NULL CHECK (previous_hash ~ '^[0-9a-f]{64}$'),
    hash CHAR(64) NOT NULL CHECK (hash ~ '^[0-9a-f]{64}$'),
    event_id UUID NOT NULL UNIQUE,
    PRIMARY KEY (producer, seq)
);

-- Append-only evidence, like audit_entries and audit_anchor. A trigger rather than their
-- DO INSTEAD NOTHING rules: a rule cannot cover TRUNCATE, and it hides the attempt. The
-- watermark above stays mutable, because it is the moving head.
CREATE FUNCTION audit_producer_commitment_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'audit_producer_commitment is append-only: % refused', TG_OP;
END;
$$;
CREATE TRIGGER audit_producer_commitment_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_producer_commitment
    FOR EACH STATEMENT EXECUTE FUNCTION audit_producer_commitment_append_only();
