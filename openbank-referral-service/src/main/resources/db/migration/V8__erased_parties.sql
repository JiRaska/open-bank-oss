-- #15755: the ids of parties this service has erased. A late event or a request that was already running can
-- still hold such an id; the insert is then refused instead of bringing the party back.
-- It holds the bare id and the time, nothing about the person.
-- Rollback: previous image first (this one reads the table on every insert), then
--   DROP TABLE erased_parties; DELETE FROM flyway_schema_history WHERE version = '8';
CREATE TABLE erased_parties (
    party_id UUID PRIMARY KEY,
    erased_at TIMESTAMPTZ NOT NULL
);
