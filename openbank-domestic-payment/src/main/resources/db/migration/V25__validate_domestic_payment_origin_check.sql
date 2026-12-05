-- ADR-0400 D7: validate the origin CHECK added NOT VALID by V24. Its own migration, so its own
-- transaction: VALIDATE CONSTRAINT takes SHARE UPDATE EXCLUSIVE, so reads and writes continue
-- while existing rows are scanned (all of them carry NULL origin columns and pass).
-- Rollback: none needed; dropping the constraint is covered by V24's rollback note.
SET LOCAL lock_timeout = '5s';

ALTER TABLE domestic_payments VALIDATE CONSTRAINT chk_domestic_payment_origin;
