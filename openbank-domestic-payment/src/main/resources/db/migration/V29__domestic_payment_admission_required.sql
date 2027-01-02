-- ADR-0374: which payments only the admission chain admits, and when it did.
--   admission_required   set when the payment is created while the chain is on, or when the chain first decides.
--   admitted_at          when the chain admitted it.
-- Nullable, no default: metadata-only, no backfill. NULL means that the payment does not go through the
-- chain. An earlier release writes the same while both releases run.
--
-- ROLLBACK: first switch openbank.domestic.admission.enabled off and wait until no payment with
-- admission_required is RECEIVED or HELD, then roll the code back. The columns can stay. To remove them:
--   ALTER TABLE domestic_payments DROP COLUMN admitted_at, DROP COLUMN admission_required;
SET LOCAL lock_timeout = '5s';

ALTER TABLE domestic_payments
    ADD COLUMN admission_required BOOLEAN,
    ADD COLUMN admitted_at TIMESTAMPTZ;
