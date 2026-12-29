-- #15755: the ids of parties this service has erased. A late event, a retried job or a resumed bulk run
-- can still hold such an id; the insert is then refused instead of bringing the party back.
-- It holds the bare id and the time, nothing about the person, and only while it is needed for that.
-- Rollback: previous image first (this one reads the table on every enrolment), then
--   DROP TABLE erased_parties; DELETE FROM flyway_schema_history WHERE version = '25';
-- After that, a write that is already on its way can enrol an erased party again.
CREATE TABLE erased_parties (
    party_id UUID PRIMARY KEY,
    erased_at TIMESTAMPTZ NOT NULL
);
