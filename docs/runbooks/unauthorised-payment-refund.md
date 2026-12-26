# Runbook: refund of an unauthorised payment (#15759)

The legal deadline is the end of the business day after the customer reported the payment
(Directive 2015/2366 Art. 73). dispute-service decides, transaction-service pays.

## The alerts

- `UnauthorisedRefundDueToday` (warning): today is the last day. Finish these before the end of the day.
- `UnauthorisedRefundOverdue` (critical): the last day is over and the customer has no money back.

Find the disputes and what each one waits for. For the warning, use `=` instead of `<`:

```sql
SELECT id, reference, refund_status, refund_due_date, refund_reason
FROM disputes
WHERE refund_due_date < (now() AT TIME ZONE 'Europe/Prague')::date
  AND refund_status IN ('UNDECIDED', 'AWAITING_APPROVAL', 'REQUESTED', 'REFUSED', 'MANUAL_DUE',
                        'MANUAL_UNCONFIRMED')
ORDER BY refund_due_date;
```

| Status | What to do |
|---|---|
| `UNDECIDED` | Decide the claim: `POST /api/v1/disputes/{id}/resolve` |
| `AWAITING_APPROVAL` | Somebody who neither decided nor corrected the claim reads the dispute and approves it: `POST /api/v1/disputes/{id}/refund/approve` with `{"revision": <refund.revision>}`. A `409` means it changed meanwhile: read it again |
| `REQUESTED` | Not booked yet. See "The booking" below, and look for a record in `openbank.dlq.dispute-service.refund-outcome-in` |
| `REFUSED` | See "A refused claim" below |
| `MANUAL_DUE` | Read `refund_reason` first, see "Manual refund" below |
| `MANUAL_UNCONFIRMED` | A person who did not record it (`refund.changedBy`) checks that the payment arrived and confirms: `POST /api/v1/disputes/{id}/refund/manual-payment/confirm` with the `revision` they read. A wrong reference is replaced by recording the payment again |

Never pay a refund by hand in any other status: it may be booked at the same time.

## A refused claim

`refund_reason` says what did not match. Stay on this dispute: a new one would start a new deadline,
and the legal one runs from the first report.

| Reason | What to do |
|---|---|
| `AMOUNT_MISMATCH`, `CURRENCY_MISMATCH` | Correct the claim to what was debited (`base_amount` and `base_currency_code` of the transaction): `POST /api/v1/disputes/{id}/refund/correct`. This is a new decision, so another person approves it |
| `ALREADY_REFUNDED` | The payment was reversed, or another dispute claimed it. Check that the money arrived, then `PUT` the status `RESOLVED_MERCHANT` |
| `ORIGINAL_NOT_COMPLETED` | Wait until the payment is final, then correct the claim with the same amount to ask again |
| `DECIDED_BEFORE_REFUNDS` | The claim was accepted before refunds were booked. See "Before switching on" |
| `REQUEST_CHANGED` | A later request named another payment, account or deadline than the first one. dispute-service never does that, so this is a defect. Report it, and correct the claim with the same amount to ask again |
| `FOUR_EYES_MISSING` | dispute-service always sends two people, so this is a defect. Report it, and correct the claim with the same amount to ask again |
| `ORIGINAL_NOT_FOUND`, `ACCOUNT_MISMATCH`, `ORIGINAL_NOT_A_CUSTOMER_PAYMENT` | The dispute names a wrong payment or account, which cannot be changed. Open a dispute for the right payment, work it against the due date of **this** one, and close this one only after the refund is paid |

`RESOLVED_MERCHANT` is only for a claim that is wrong or already paid, never to clear the alert.

## Manual refund

Before every manual payment:

1. Read the timeline of the dispute. If an earlier request was already paid by hand, record that payment
   instead of paying again. A claim that was closed and reopened comes back here for that reason.
2. Look for a booking: `SELECT refund_transaction_id FROM dispute_refunds WHERE dispute_id = '<id>';`. If
   there is one, `GET /api/v1/journals/transaction/{refund_transaction_id}` must return no journal. The
   service checks this too, but a posting that timed out can still arrive after its check. If there is a
   journal, do not pay: the customer has the money. Report it.

| Reason | What to do |
|---|---|
| `AUTOMATIC_REFUND_OFF`, `ACCOUNT_NOT_CREDITABLE` | Pay the customer |
| `PAYMENT_FAILED` | The ledger refused the posting, for example because the day was closed. Make sure it has no journal for `refund_transaction_id` (`GET /api/v1/journals/transaction/{id}`), then pay the customer |
| `OWN_ACCOUNT_TRANSFER` | Both accounts belong to one customer. Decide: pay if somebody else took the money from the other account, otherwise `PUT` the status `RESOLVED_MERCHANT`. The payment stays claimed in transaction-service, so a later dispute about it is refused |

After paying, record it (`POST /api/v1/disputes/{id}/refund/manual-payment` with the payment
reference), and a different person confirms it. Until then the refund counts as not paid.

## The booking

dispute-service asks for a refund once two people accepted the claim. The request is stored in
`dispute_refunds` and driven by a schedule every 10 seconds.

- **Switch:** `DISPUTE_REFUND_BOOKING_ENABLED`, default `false`. While it is off, every accepted refund
  goes to `MANUAL_DUE` with the reason `AUTOMATIC_REFUND_OFF` and staff pay it. Switching it on books
  only refunds accepted afterwards. Switching it off still finishes refunds already booked.
- **State of one refund:**
  `SELECT status, refusal_reason, refund_transaction_id, due_date FROM dispute_refunds WHERE dispute_id = '<id>';`
- **`RECEIVED` for minutes:** account-service or the database is unavailable; the log says
  `stays RECEIVED and is retried`. Nothing is lost.
- **`BOOKING` for minutes:** the payment workflow `payment-<refund_transaction_id>` is waiting for the
  ledger. Look at it in Temporal. If the ledger refuses the posting for good and the activity is still
  retried, a worker without the refund code runs it: see "The payment worker" below.
- **`REFUSED`** is decided again only when dispute-service sends a higher `attempt`. In any other state a
  higher attempt is answered but never booked.
- **No row:** the request was dead-lettered to
  `openbank.dlq.transaction-service.dispute-refund-requests-in`. Fix the cause and replay the record;
  a replay cannot pay twice.
- **Old records in that topic:** on its first start the consumer reads `UNAUTHORIZED` requests sent before
  refunds existed. They have no `refundAttempt` and are dead-lettered. Do not replay them: their claims
  are the `DECIDED_BEFORE_REFUNDS` ones below.
- **A payment that was refunded cannot be reversed** (409), and a reversed one is not refunded. If the
  payment also comes back from the scheme, settle that return by hand.

Never delete a row from `dispute_refunds`: it is what stops a second refund.

## Before switching on

Clear the claims accepted before refunds existed while the switch is still off:

```sql
SELECT id, reference, amount, currency, refund_due_date FROM disputes
WHERE refund_reason = 'DECIDED_BEFORE_REFUNDS' ORDER BY refund_due_date;
```

Look up whether each customer was already paid by hand. Then correct the claim with the debited
amount, approve it, and wait for `MANUAL_DUE`. Record the earlier payment, or pay now and record that.

### The outcome events

transaction-service reports every outcome through its outbox, also `MANUAL_DUE` while the switch is off.
While `OPENBANK_OUTBOX_DISPATCH_ENABLED` is `false` on its API, no outcome leaves the service: the dispute
stays `REQUESTED` until the alert fires. So dispatch must run before staff approve refunds at all. Until
then read the state in `dispute_refunds`.

### The payment worker

The step that ends a refund after a final refusal by the ledger runs in the retained Temporal worker, not
in the API pods. Workers are pinned to an image and auto-deploy does not update them. With an older worker
such a refund stays `BOOKING` and never becomes `MANUAL_DUE`.

1. Prepare a worker from an image that contains the refund code and make its version Current, as described
   in `openbank-transaction-service/src/main/resources/docs/temporal-worker-versioning.en.md`. The image tag
   ends with the commit it was built from. This must succeed, with the merge commit of the refund change:
   `git merge-base --is-ancestor <refund merge commit> <commit of the image>`.
2. Prove that this worker is Current:

   ```sh
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments worker deployment describe --name payment-execution
   temporal --address temporal-frontend.temporal.svc.cluster.local:7233 \
     --namespace openbank-payments worker deployment describe-version \
     --deployment-name payment-execution --build-id <digest of the new image>
   ```

   The current version must have the new digest as its build ID, no other version may be ramping, and
   the version must list both the workflow and the activity task queue `openbank-payment-execution`.
3. Only then switch on. After the first refund, `temporal workflow describe --workflow-id
   payment-<refund_transaction_id>` must show the same build ID.

Routing back to an older worker needs the switch off first. A running workflow stays with the version it
started on. `test_retained_worker.py` rejects a manifest with the switch on while it has only workers
from before the refund change. It cannot see which version is Current; step 2 does that.

A change of the switch, like every change of the API pod template, also restarts each retained worker pod
once, because the workers are rendered from that template. A worker has one replica, so its tasks wait
in Temporal for the restart and continue afterwards.

### Gaps in the code

Two gaps must be closed in the code first. Until then staff cover them, and the switch stays off:

- A final refusal by the ledger can race an earlier posting that timed out: the journal arrives after the
  check, and a person pays as well.
- When account-service cannot name the owner of the receiving account of a transfer, the own-account
  check cannot finish and the refund stays `RECEIVED`.
