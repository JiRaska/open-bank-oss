-- ADR-0406 D4: independent monotonic commitment head maintained by audit-service.
-- audit_producer_commitment keeps every accepted link, so a late redelivery of an older one can be
-- told apart from a forged one.
-- Rollback: DROP TABLE audit_producer_commitment, audit_producer_watermark; legal-process V14 outbox rows remain for replay.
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
