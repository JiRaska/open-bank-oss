-- ADR-0374 point 12: the person who created a payment takes no part in the decision on its hold.
--   initiated_by_account   login account that created the payment
--   initiator_person_id    that account's person id (token claim person_id), when it has one
-- Nullable, no default: metadata-only. No backfill. NULL means that no creator is stored; the
-- PAYMENT_HELD event then names the creator as "unknown".
--
-- ROLLBACK: roll the code back first, then
--   ALTER TABLE domestic_payments DROP COLUMN initiator_person_id, DROP COLUMN initiated_by_account;
-- The columns can also stay: both are nullable.
SET LOCAL lock_timeout = '5s';

ALTER TABLE domestic_payments
    ADD COLUMN initiated_by_account VARCHAR(255),
    ADD COLUMN initiator_person_id VARCHAR(255);
