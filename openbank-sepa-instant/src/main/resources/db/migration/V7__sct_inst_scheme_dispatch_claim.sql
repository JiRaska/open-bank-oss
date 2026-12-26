-- #19436: an SCT Inst payment could be submitted to the scheme twice. The unique idempotency key
-- was checked only in memory, the row was inserted after the scheme call, and the gateway client
-- retried after a timeout. A failed save after acceptance left no row, so a retry sent again.
--
-- scheme_cleared distinguishes a screening hold, which must not be submitted on a later retry,
-- from a payment whose claim was released because the gateway proved nothing was sent.
-- scheme_dispatched_at is committed before the scheme call. Non-null means the payment may
-- already have been sent. The service refuses to submit such a payment again.
--
-- ROLLBACK: ALTER TABLE sct_inst_payments DROP COLUMN scheme_dispatched_at, DROP COLUMN scheme_cleared;
-- Dropping them restores the inability to tell "never sent" from "sent, bookkeeping failed".

ALTER TABLE sct_inst_payments
    ADD COLUMN scheme_cleared BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN scheme_dispatched_at TIMESTAMPTZ;

CREATE INDEX idx_sct_inst_dispatched_unconfirmed
    ON sct_inst_payments (scheme_dispatched_at)
    WHERE status = 'PENDING' AND scheme_dispatched_at IS NOT NULL;
