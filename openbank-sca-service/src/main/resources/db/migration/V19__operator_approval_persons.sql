-- The person behind the maker and the checker of an operator approval (token claim person_id), so the two
-- can be compared as persons and not only as accounts. NULL when the token named no person, and for every
-- row written before this migration: such a record is compared by account, which V15 already enforces.
-- Not backfilled. The ids are deleted together with their row (openbank.sca.approval-retention-days).
--
-- Rollback: an abort during the canary returns to the earlier image; after the full rollout, roll forward.
-- In both cases keep QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true, the nullable columns and the check.
-- Set that variable in a rollout of its own before this migration runs.
-- To remove the columns, once no replica of a version that writes them is left:
--   ALTER TABLE sca_operator_approvals DROP CONSTRAINT ck_sca_operator_approvals_persons;
--   ALTER TABLE sca_operator_approvals DROP COLUMN maker_person_id, DROP COLUMN decided_by_person_id;
-- Locking: ACCESS EXCLUSIVE for a catalogue change and one scan of the approvals table. lock_timeout bounds
-- the wait; on timeout the migration rolls back and the next start retries it.
SET LOCAL lock_timeout = '5s';

ALTER TABLE sca_operator_approvals
    ADD COLUMN maker_person_id TEXT,
    ADD COLUMN decided_by_person_id TEXT,
    ADD CONSTRAINT ck_sca_operator_approvals_persons CHECK (
        (decided_by_person_id IS NULL OR decided_by IS NOT NULL)
        AND (maker_person_id IS NULL OR decided_by_person_id IS NULL OR maker_person_id <> decided_by_person_id)
    );
