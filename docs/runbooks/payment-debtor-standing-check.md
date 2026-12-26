# Runbook — debtor account check before submission

A payment is sent only after account-service answered `standing.mayDebit: true` for its debtor account. The
behaviour is described in the domestic payment service's operations page. Never work around the check by changing a payment row.

- **`DomesticDebtorStandingUnavailable`** — payments are waiting. Check that account-service is up and answers
  from the `payments` namespace, then its logs for authorization errors and for restriction coverage that could
  not be verified (it answers `ACCOUNT_RESTRICTION_UNKNOWN` then). If `AccountRestrictionSourceFailureActive` fires
  too, that is the cause: follow its runbook, a restart does not help. Waiting payments continue by themselves if
  the answer returns within about 7 minutes of their first attempt, or less if no worker was running meanwhile.
  Two missed answers in 15 minutes are enough for this alert, so it comes before the first rejection.
- **`DomesticDebtorStandingGivenUp`** — some payments ended `REJECTED` with `TECHNICAL_ERROR`. They were neither
  sent nor booked, and a delegated spend was released by the status event. Restore account-service as above. The
  account owner is told by a run named `domestic-failed-notice-<payment id>`, which retries for 7 days until the
  owner can be resolved. The payer submits a new payment; a rejected one cannot be resumed. This finds them, read-only:

  ```sql
  SELECT payment_id, debtor_account_id, updated_at FROM domestic_payments
  WHERE status = 'REJECTED' AND reject_reason = 'TECHNICAL_ERROR'
    AND reject_detail LIKE '%required check did not complete%' ORDER BY updated_at DESC LIMIT 50;
  ```

- **`DomesticDebtorStandingRefusalsHigh`** — compare the refused payments (`reject_reason =
  'DEBTOR_ACCOUNT_BLOCKED'`) by `debtor_account_id`. One shared account that a service pays out from has to be
  `ACTIVE` and unrestricted. Many different accounts point to a wrong answer from account-service. Do not tell
  a customer why the account may not be debited.
- **`DomesticPaymentAbandonedRejected`** — a payment's run failed before submission, usually because no payment
  worker ran for ten minutes. The payment was provably not sent and ended `REJECTED`. Check the domestic-payment
  pods and the Temporal frontend. The log line `was never sent and its run failed` names each payment. The label
  `step` says how it ended:
  - `technical`: no control objected. `TECHNICAL_ERROR`, the owner is told and submits a new payment.
  - `fraud`, `sanctions`: the decision was already taken and is kept (`FRAUD_SUSPECTED`, `SANCTIONS_HIT`). The owner
    is told nothing; handle it like any other payment rejected for that reason.
  - `unclear`: the run failed in the fraud check or in a step that is not known, so a control may have objected.
    `TECHNICAL_ERROR`, and the owner is told nothing. Look for a review case of the payment and at its run in
    Temporal, then the fraud team decides what the owner is told.
- **`DomesticPaymentAbandonedCheckFailing`** — the sweep keeps failing on one or more payments. The log line `could
  not settle the state of payment` names each and gives the cause. If every payment is named, look at Temporal and the
  database first. If it is always the same one, look at its run in Temporal and follow the section below.
- **`DomesticPaymentNoticeGivenUp`** — the log line `was not told` names the payment. For 7 days either its
  account owner could not be read from account-service, or Kafka did not accept the notice
  (`openbank.notification.requests`). Find out which, then tell the owner by another way, without naming a control.

## Before the first deployment to an environment

The sweep starts with the deployment if scheme submission is enabled. It ends every old `VALIDATED` payment without
a dispatch claim whose failed run Temporal still knows, and tells the owner where the list above says so. Count them
first, read-only:

```sql
SELECT count(*), min(updated_at) FROM domestic_payments
WHERE status = 'VALIDATED' AND scheme_dispatched_at IS NULL AND updated_at < now() - interval '12 minutes';
```

If the count is not 0, go through these payments and decide with operations whether they may be ended, before you
deploy.

## A payment that stays `VALIDATED`

`DomesticPaymentStrandedBeforeClearing` names it. The sweep rejects only what provably was not sent: no
`scheme_dispatched_at`, and a run that Temporal reports as failed. Read the rest, read-only:

```sql
SELECT payment_id, scheme_dispatched_at, updated_at FROM domestic_payments
WHERE status = 'VALIDATED' ORDER BY updated_at LIMIT 50;
```

- **`scheme_dispatched_at` is set:** the payment may have been sent. Do not reject or resubmit it. Reconcile it
  with the scheme's own record first.
- **It is empty:** nothing was sent. Look at the run `domestic-payment-<payment id>` in Temporal. If it is open,
  leave it. If it completed, the scheme was unreachable, and an operator may reject the payment through the status
  endpoint, which refuses if a claim appeared meanwhile.
- **The run was cancelled or terminated, or is no longer known:** nothing ends the payment automatically, because
  somebody stopped the run and may have had a reason. Before rejecting, look at the last steps of the run and for a
  review case of the payment. If a fraud or screening decision was taken, or the fraud check has no recorded
  result, the fraud team decides the reason and what the owner is told.
