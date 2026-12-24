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
