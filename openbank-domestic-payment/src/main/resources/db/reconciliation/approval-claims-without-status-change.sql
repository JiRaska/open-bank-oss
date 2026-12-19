-- Consumed four-eyes approvals with no status change behind them. READ-ONLY, safe on a replica.
--
-- The authorization interceptor commits EXECUTED on the approval, then the handler moves the payment
-- in a second transaction. A crash between the two, or a refusal by the handler (unknown payment,
-- invalid transition), consumes the approval without an effect. Nothing executed twice, and nothing
-- retries it: the maker needs a new approval.
--
-- Evidence is exact: the transaction that changes the status also writes the id of the approval it
-- spent to domestic_payment_outbox.consumed_approval_id. A claim is listed when no row carries its id.
-- A change made by the payment workflow or under another approval carries a different id or none, so it
-- neither hides a lost claim nor is reported itself. Claims younger than five minutes may still be
-- running and are left out.
--
-- Valid only for approvals claimed after EVERY replica runs a build that writes that column. An older
-- replica changes the status without recording the id, so its claims are listed although they took effect.
--
-- next_status_change_at is the payment's first status change after the claim, whoever made it, for
-- example the maker's second attempt. Compare the payment with summary, the request that was approved.
--
-- Coverage ends with retention: approvals are deleted one day after expires_at, about two days after
-- creation. SENT outbox rows must outlive them (openbank.outbox.retention.sent-days, default 7);
-- with a shorter setting, claims that did take effect are listed as well.
SELECT a.id                AS approval_id,
       a.resource_id       AS payment_id,
       p.status            AS payment_status,
       a.maker_id,
       a.decided_by,
       a.claimed_at,
       a.summary,
       next.changed_at     AS next_status_change_at
FROM domestic_operator_approvals a
CROSS JOIN LATERAL (
    SELECT CASE WHEN a.resource_id ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
                THEN a.resource_id::uuid END AS payment_id
) target
LEFT JOIN domestic_payments p ON p.payment_id = target.payment_id
LEFT JOIN LATERAL (
    SELECT min(o.created_at) AS changed_at
    FROM domestic_payment_outbox o
    WHERE o.aggregate_id = target.payment_id
      AND o.event_type = 'domestic.payment.status-changed'
      AND o.created_at >= a.claimed_at
) next ON TRUE
WHERE a.status = 'EXECUTED'
  AND a.action = 'domestic-payment.transitionStatus'
  AND a.claimed_at < now() - INTERVAL '5 minutes'
  AND NOT EXISTS (
      SELECT 1
      FROM domestic_payment_outbox o
      WHERE o.aggregate_id = target.payment_id
        AND o.consumed_approval_id = a.id
  )
ORDER BY a.claimed_at, a.id;
