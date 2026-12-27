-- #15724: an MT103 is sent only after account-service confirms that the ordering customer's
-- account may be debited. When there is no answer the message stays VALIDATED and is checked again
-- a bounded number of times.
--
-- debtor_standing_next_at is set when a new MT103 is stored and by that check. NULL means "not on the retry schedule", so
-- every row that exists when this migration runs, VALIDATED ones included, is never picked up.
--
-- ROLLBACK: DROP INDEX idx_swift_messages_debtor_standing_due;
--           ALTER TABLE swift_messages DROP COLUMN debtor_standing_next_at,
--                                      DROP COLUMN debtor_standing_attempts;
-- Run it only after the service version that reads these columns is gone. Messages waiting for a
-- retry then stay VALIDATED and unsent for an operator.

ALTER TABLE swift_messages
    ADD COLUMN debtor_standing_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN debtor_standing_next_at TIMESTAMPTZ;

CREATE INDEX idx_swift_messages_debtor_standing_due
    ON swift_messages (debtor_standing_next_at)
    WHERE status = 'VALIDATED' AND debtor_standing_next_at IS NOT NULL;
