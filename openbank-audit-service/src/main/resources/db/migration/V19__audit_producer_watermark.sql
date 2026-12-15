-- ADR-0406 D4: independent monotonic commitment head maintained by audit-service.
-- Rollback: DROP TABLE audit_producer_watermark; legal-process V14 outbox rows remain for replay.
CREATE TABLE audit_producer_watermark (
    producer VARCHAR(64) PRIMARY KEY,
    seq BIGINT NOT NULL CHECK (seq > 0),
    hash CHAR(64) NOT NULL CHECK (hash ~ '^[0-9a-f]{64}$'),
    event_id UUID NOT NULL UNIQUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
