-- #19354: a payment instruction can be claimed as REFUSED, so that "pay" and "refuse" compete for the
-- same unique idempotency_key. The first row wins and the other attempt reads it: an annuity premium is
-- either paid or compensated, never both. A REFUSED row has no payment_ref and states its reason.
-- Additive: no existing row changes, and every status written before stays valid.
--
-- Rolling deployment: a pod without this change does not know REFUSED. It fails to read the row, treats
-- that as a refusal by the rail, and never sends the payment. But it checks the partner before it reads
-- any row: if a partner is disabled after a new pod has paid, an old pod can cancel and compensate. Disable
-- no partner during the rollout, or stop the old pods completely first. Run the query in the service docs
-- before AND after the rollout. The same holds while an old version runs after a rollback.
--
-- Rollback: roll back the application only and keep this schema; the old application works with it.
-- Never turn a REFUSED row into PENDING: the premium would be paid after it was compensated.
-- To restore the old constraints, stop the exit workflows first and remove the REFUSED rows only when
-- no purchase in status APPLIED refers to one:
--   SELECT i.idempotency_key FROM pension_payment_instructions i JOIN pension_annuity_purchases p
--       ON i.idempotency_key = 'pension-annuity-' || p.aggregate_id || '-premium'
--    WHERE i.status = 'REFUSED' AND p.status = 'APPLIED';   -- must return nothing
--   DELETE FROM pension_payment_instructions WHERE status = 'REFUSED';
--   then recreate both constraints as V7 and V4 define them, and drop refusal_reason.

ALTER TABLE pension_payment_instructions ADD COLUMN refusal_reason TEXT;

ALTER TABLE pension_payment_instructions DROP CONSTRAINT pension_payment_instructions_status_known;
ALTER TABLE pension_payment_instructions
    ADD CONSTRAINT pension_payment_instructions_status_known
        CHECK (status IN ('PENDING', 'SENT', 'SETTLED', 'REJECTED', 'REFUSED'));

ALTER TABLE pension_payment_instructions DROP CONSTRAINT pension_payment_instructions_ref_when_sent;
ALTER TABLE pension_payment_instructions
    ADD CONSTRAINT pension_payment_instructions_ref_when_sent
        CHECK (CASE status
                   WHEN 'REFUSED' THEN payment_ref IS NULL AND refusal_reason IS NOT NULL
                   WHEN 'PENDING' THEN TRUE
                   ELSE payment_ref IS NOT NULL
               END);
