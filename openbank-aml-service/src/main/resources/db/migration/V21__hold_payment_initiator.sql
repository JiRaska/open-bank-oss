-- ADR-0374 point 12: the person who created a payment takes no part in the decision on its hold.
-- Written only by the held-payment intake, from the rail's PAYMENT_HELD event:
--   payment_initiated_by          login account that created the payment
--   payment_initiator_person_id   that account's person id (token claim person_id), when it has one
-- Nullable, no default: metadata-only on Postgres. No backfill. NULL means that the rail did not say.
--
-- Rollback: roll the code back first, then
--   ALTER TABLE aml_cases DROP COLUMN payment_initiator_person_id;
--   ALTER TABLE aml_cases DROP COLUMN payment_initiated_by;
ALTER TABLE aml_cases ADD COLUMN payment_initiated_by VARCHAR(255);
ALTER TABLE aml_cases ADD COLUMN payment_initiator_person_id VARCHAR(255);
