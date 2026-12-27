-- #19423: validate the checks V17 added NOT VALID, in a separate transaction, so reads and writes
-- continue while existing rows are scanned. Every existing row has an empty marker and passes.
-- Rollback: none needed; dropping the constraints is covered by V17's rollback note.
SET LOCAL lock_timeout = '5s';

ALTER TABLE sepa_payments VALIDATE CONSTRAINT sepa_scheme_verdict_known;
ALTER TABLE sepa_payments VALIDATE CONSTRAINT sepa_sent_payment_not_failed;
