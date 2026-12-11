-- ADR-0397 D2 S1: a dead-lettered or malformed source offset permanently bars proof of absence.
-- Rollback: DROP TABLE account_restriction_source_failure;
CREATE TABLE account_restriction_source_failure (
    topic TEXT NOT NULL,
    source_partition INTEGER NOT NULL,
    source_offset BIGINT NOT NULL,
    failed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (topic, source_partition, source_offset)
);
