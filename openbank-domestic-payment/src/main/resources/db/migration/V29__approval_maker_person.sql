-- Retain the identity-provider person claim across operator sessions and application nodes.
-- A nullable column without a default is metadata-only. Limit the ACCESS EXCLUSIVE wait.
-- Rollback: leave the column installed and drain all live approvals before reverting writers.
-- Older records have no person claim. The typed payment disposition refuses unbound records.
SET LOCAL lock_timeout = '5s';

ALTER TABLE domestic_operator_approvals ADD COLUMN maker_person_id TEXT;
