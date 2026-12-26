-- #19437: an MT103 could be submitted to the scheme twice. The gateway client retried after a
-- timeout, and a failed write after acceptance left the row VALIDATED with no record that the
-- message had left.
--
-- scheme_dispatched_at is committed before the scheme call. Non-null means the message may already
-- have been sent. The service refuses to submit such a message again and leaves it VALIDATED for
-- an operator. The claim is cleared only when the gateway proves the request never left.
--
-- ROLLBACK: ALTER TABLE swift_messages DROP COLUMN scheme_dispatched_at;
-- Dropping it restores the inability to tell "never sent" from "sent, bookkeeping failed".

ALTER TABLE swift_messages
    ADD COLUMN scheme_dispatched_at TIMESTAMPTZ;

CREATE INDEX idx_swift_messages_dispatched_unconfirmed
    ON swift_messages (scheme_dispatched_at)
    WHERE status = 'VALIDATED' AND scheme_dispatched_at IS NOT NULL;
