-- The person behind the maker and the checker of an operator approval (token claim person_id), so the two
-- can be compared as persons and not only as accounts. NULL when the token named no person, and for every
-- row written before this migration: such a record is compared by account, which V6 already enforces.
-- Not backfilled. The ids are deleted together with their row (openbank.settlement.approval-retention-days).
--
-- Rollback: keep the nullable columns and the check; earlier images ignore them. To remove them, once no
-- replica of a version that writes them is left:
--   ALTER TABLE settlement_operator_approvals DROP CONSTRAINT ck_settlement_operator_approvals_persons;
--   ALTER TABLE settlement_operator_approvals DROP COLUMN maker_person_id, DROP COLUMN decided_by_person_id;
-- Locking: ACCESS EXCLUSIVE for a catalogue change and one scan of the approvals table. lock_timeout bounds
-- the wait; on timeout the migration rolls back and the next start retries it.
SET LOCAL lock_timeout = '5s';

ALTER TABLE settlement_operator_approvals
    ADD COLUMN maker_person_id TEXT,
    ADD COLUMN decided_by_person_id TEXT,
    ADD CONSTRAINT ck_settlement_operator_approvals_persons CHECK (
        (decided_by_person_id IS NULL OR decided_by IS NOT NULL)
        AND (maker_person_id IS NULL OR decided_by_person_id IS NULL OR maker_person_id <> decided_by_person_id)
    );
