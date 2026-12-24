# Runbook: refund of an unauthorised payment (#15759)

The legal deadline is the end of the business day after the customer reported the payment
(Directive 2015/2366 Art. 73). dispute-service decides, transaction-service pays.

## The alert

Alert `UnauthorisedRefundOverdue`: a customer reported an unauthorised payment and has no money back
after the next business day. Find the disputes and what each one waits for:

```sql
SELECT id, reference, refund_status, refund_due_date, refund_reason
FROM disputes
WHERE refund_due_date < (now() AT TIME ZONE 'Europe/Prague')::date
  AND refund_status IN ('UNDECIDED', 'AWAITING_APPROVAL', 'REQUESTED', 'REFUSED', 'MANUAL_DUE')
ORDER BY refund_due_date;
```

| Status | What to do |
|---|---|
| `UNDECIDED` | Decide the claim: `POST /api/v1/disputes/{id}/resolve` |
| `AWAITING_APPROVAL` | A second person approves: `POST /api/v1/disputes/{id}/refund/approve` |
| `REQUESTED` | Not booked yet. See "The booking" below, and look for a record in `openbank.dlq.dispute-service.refund-outcome-in` |
| `REFUSED` | The request does not match the payment, see `refund_reason`. Close the dispute with `RESOLVED_MERCHANT`; if the claim itself is right, open a new dispute with the correct facts |
| `MANUAL_DUE` | Pay the customer outside the automatic refund, then record it: `POST /api/v1/disputes/{id}/refund/manual-payment` |

Never pay a refund by hand in any other status: it may be booked at the same time.

## The booking

dispute-service asks for a refund once two people accepted the claim. The request is stored in
`dispute_refunds` and driven by a schedule every 10 seconds.

- **Switch:** `UNAUTHORISED_REFUND_ENABLED`, default `false`. While it is off, every accepted refund
  goes to `MANUAL_DUE` with the reason `AUTOMATIC_REFUND_OFF` and staff pay it. Switching it on books
  only refunds accepted afterwards. Switching it off still finishes refunds already booked.
- **State of one refund:**
  `SELECT status, refusal_reason, refund_transaction_id, due_date FROM dispute_refunds WHERE dispute_id = '<id>';`
- **`RECEIVED` for minutes:** account-service or the database is unavailable; the log says
  `stays RECEIVED and is retried`. Nothing is lost.
- **`BOOKING` for minutes:** the payment workflow `payment-<refund_transaction_id>` is waiting for the
  ledger. Look at it in Temporal.
- **No row:** the request was dead-lettered to
  `openbank.dlq.transaction-service.dispute-refund-requests-in`. Fix the cause and replay the record;
  a replay cannot pay twice.
- **A payment that was refunded cannot be reversed** (409), and a reversed one is not refunded. If the
  payment also comes back from the scheme, settle that return by hand.

Never delete a row from `dispute_refunds`: it is what stops a second refund.
