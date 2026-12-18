-- Consumed four-eyes approvals with no status change behind them. READ-ONLY, safe on a replica.
--
-- The authorization interceptor commits EXECUTED on the approval, then the handler moves the payment
-- in a second transaction. A crash between the two, or a refusal by the handler (unknown payment,
-- invalid transition), consumes the approval without an effect. Nothing executed twice, and nothing
-- retries it: the maker needs a new approval.
--
-- Evidence: PATCH /status writes the payment and one domestic.payment.status-changed outbox row in one
-- transaction, in the same request and JVM clock as the claim. A claim is listed when no such row for
-- its payment exists in the five minutes after claimed_at. Claims younger than that are in flight.
--
-- What a row does and does not establish:
--  * listed: no status change of any kind was recorded for that payment in the window.
--  * not listed: SOME status change was. The rail's own workflow writes the same event and the event
--    names no approval, so a rail transition inside the window hides a lost one.
--  * later_status_change_at: the first change after the window, for example the maker's second attempt.
--    Compare the payment with summary, which is the request the checker approved.
-- Coverage ends with retention: approvals are deleted one day after expires_at. Run it daily while the
-- postgres store is in use. Outbox rows outlive approvals only while openbank.outbox.retention.sent-days
-- stays above the approval lifetime plus that day (default 7 against 2).
SELECT a.id                AS approval_id,
       a.resource_id       AS payment_id,
       p.status            AS payment_status,
       a.maker_id,
       a.decided_by,
       a.claimed_at,
       a.summary,
       later.changed_at    AS later_status_change_at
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
      AND o.created_at >= a.claimed_at + INTERVAL '5 minutes'
) later ON TRUE
WHERE a.status = 'EXECUTED'
  AND a.action = 'domestic-payment.transitionStatus'
  AND a.claimed_at < now() - INTERVAL '5 minutes'
  AND NOT EXISTS (
      SELECT 1
      FROM domestic_payment_outbox o
      WHERE o.aggregate_id = target.payment_id
        AND o.event_type = 'domestic.payment.status-changed'
        AND o.created_at >= a.claimed_at
        AND o.created_at < a.claimed_at + INTERVAL '5 minutes'
  )
ORDER BY a.claimed_at, a.id;
