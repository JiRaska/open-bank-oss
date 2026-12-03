-- ADR-0400 D7: the spending-mandate id + revision an approval was checked against, written in the
-- approval's own transaction, so an approval retry answers with the same evidence the first answer
-- carried and a retried payment is stamped identically. Both NULL when no mandate bound it.
-- Nullable, no default: catalogue-only, no table rewrite; lock_timeout bounds the ACCESS EXCLUSIVE wait.
-- Rollback: a forward migration dropping the two columns; the approve path then reports none on retry.
SET LOCAL lock_timeout = '5s';

ALTER TABLE delegation_payment_proposals
    ADD COLUMN checked_mandate_id UUID,
    ADD COLUMN checked_mandate_revision BIGINT;
