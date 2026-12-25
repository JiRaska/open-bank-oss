# Payment rails: unsettled booking (mismatch, FAILED replay, 409, unexpected status)

Issue #13623. The rails count a customer leg as booked in transaction-service only on HTTP 201 +
`COMPLETED` + a full match to the request. Every other answer leaves the payment holding with its
durable booking clock open, and transaction-service replays the stored answer for a key, so a
deterministic answer comes back the same on every retry. These alerts name that state:

| Alert | Rail label | Held in | Key | SLA |
|---|---|---|---|---|
| `SepaPaymentBookingUnsettled` | `SEPA` | `PROCESSING` | `sepa-settlement-<paymentId>` | 30m |
| `SepaPaymentRefundUnsettled` | `SEPA` (`operation="refund"`) | `PROCESSING`/`COMPLETED` + open return intent | `sepa-reversal-<paymentId>` | 1h |
| `SepaPaymentDispatchUnknown` | `SEPA` (`state="unknown"`) | `VALIDATED` | none, same section | 15m |
| `SepaPaymentDispatchHeld`, `SepaPaymentDispatchHeldMore` | `SEPA` (`state="held"`) | `VALIDATED` | none, see "SEPA payments before the scheme's answer" | 15m |
| `SepaPaymentNotSubmitted` | `SEPA` (`state="unsent"`) | `VALIDATED` | none, same section | 1h |
| `DomesticPaymentBookingUnsettled` | `DOMESTIC_CZK` | `SENT_TO_CLEARING` | `domestic-settlement-<paymentId>` | 1h |
| `SwiftBookingUnsettled` | `SWIFT` | `SENT` | `swift-settlement-<messageId>` | 30m |

The rule file is `openbank-infra/gitops/components/payments/prometheus-rules-unsettled.yaml`; why
each SLA is what it is sits next to each rule. Three rules hold for every section below:

- **Never rotate a key and never use a POST as a lookup.** A new key books the money a second time.
- **A 409 or an uncertain answer is not proof that nothing was booked.** Read the row.
- **Only a re-drive closes the clock in-band.** It runs the normal code path under the same key, so the
  payment completes only on a strictly matched answer. A correction made outside it (a four-eyes
  reversal, a ledger adjustment) does not close the clock; see "Closing a corrected payment" below.

## Domestic approval claims unreconciled

Issue #19318. `DomesticApprovalClaimsUnreconciled` (warning) says the opposite of an unsettled booking
clock: a four-eyes approval was **spent with no effect at all**. The interceptor commits `EXECUTED` in
one transaction and the handler writes the payment in a second; a crash between them, or a handler
refusal (unknown payment, transition not allowed), consumed the approval and moved nothing. Nothing
retries it — a repeat with the spent id is only re-paused. The rule
(`openbank-infra/gitops/components/payments/prometheus-rules-approvals.yaml`) reads the gauge
`openbank_domestic_approval_unreconciled_claims`, which the 5-minute scheduler tick sets to the row
count of the query below. Two companions say when the finding alert itself is not to be trusted:
`DomesticApprovalReconciliationGaugeAbsent` (heartbeat present, gauge gone — the finding rule is
blind) and the fleet `WorkflowLivenessStale` for `workflow="domestic-approval-reconciliation"` (the
run stopped or fails every tick — check the pod log for an `HR000068` class failure, the
`openbank.domestic.approval-reconciliation.enabled` switch, and that the image is a `postgres`-variant
build; the default Redis image registers neither series and is silent by design).

**Never re-execute a spent approval and never set one back to `APPROVED`.** That ordering is what
makes this window safe in the first place: the reverse order could execute a payment twice, this one
can only lose it. The remedy is always the maker **resubmitting the request under a NEW approval**,
decided by a checker.

Act within the evidence window: the approval row is purged ~2 days after creation and the proof — the
status-change outbox row — disappears with `openbank.outbox.retention.sent-days` (default 7). After
those windows the query cannot answer this alert anymore.

1. **List the findings.** Run the same read-only query the scheduler runs — safe on a replica:

   ```sh
   psql -X -v ON_ERROR_STOP=1 \
     -f openbank-domestic-payment/src/main/resources/db/reconciliation/approval-claims-without-status-change.sql
   ```

   Columns: `approval_id`, `payment_id`, `payment_status`, `maker_id`, `decided_by`, `claimed_at`,
   `summary`, `next_status_change_at`. The alert is the count; this query names the rows.

2. **Confirm each claim against the payment.** Compare `next_status_change_at` — the payment's first
   status change after the claim, whoever made it — with `summary`, the request the checker approved.
   A change that does not correspond to the summary (the maker's second attempt under a fresh
   approval, a workflow-driven terminal move) still means THIS approval never took effect. A claim
   whose payment already moved as approved needs no recovery, only the record of why the id was not
   named (a pre-rollout replica; step 4).

3. **Resubmit under a NEW approval.** The maker sends the request again through the normal API; a
   second operator decides the new approval. Do not touch the spent record, and do not hand-write
   the payment status: the status-change event and the outbox id column must keep telling the truth
   to this query.

4. **Rule out the rollout artifact.** The listing is valid only for claims after EVERY replica ran
   the build that writes `domestic_payment_outbox.consumed_approval_id` (V26 era). A claim from a
   replica of the previous build can be listed although the payment moved — compare `claimed_at` with
   the rollout completion time and check the payment before asking for a new approval.

5. **Record and close.** Note per row: payment id, decision (resubmitted / no action needed / rollout
   artifact), and who made it. The gauge does **not** clear on resubmission: the spent claim keeps its
   own id, so the query lists it until the approval row is purged (~2 days after creation) — silence
   the alert in Alertmanager with the ticket id, scoped to the alert name, expiring at the purge, the
   same way "Closing a corrected payment" below works for booking clocks. Do not hand-write a
   `consumed_approval_id` to force it out; that destroys the exactness of the query.

## Domestic payments stalled before booking

`DomesticPaymentStrandedBeforeClearing` covers stale RECEIVED and VALIDATED
payments. `DomesticPaymentStuckInClearing` covers stale SENT_TO_CLEARING
payments, including payments that never opened a booking clock.

1. Assign the alert to the domestic rail owner. Record the environment, state,
   count and age of the oldest payment in the incident.
2. For RECEIVED and VALIDATED, match the payment to its workflow and screening
   outcome. For SENT_TO_CLEARING, reconcile clearing acceptance and outcome,
   then check the transaction and ledger evidence if a booking was attempted.
   For VALIDATED, [what may be rejected](payment-debtor-standing-check.md#a-payment-that-stays-validated)
   depends on the dispatch claim.
3. Record which hand-off was missing and the owner's recovery decision. Apply
   the normal recovery procedure for that rail and reuse the existing booking
   identity for any approved re-drive.
4. Confirm each affected payment has an expected terminal outcome and that the
   corresponding clearing and ledger evidence agree. Open a follow-up for the
   failure mode if a hand-off can stall without an explicit retry or escalation.

## SEPA payments before the scheme's answer

sepa-payment commits a marker (`scheme_dispatched_at`) before it calls the scheme, and never submits a
payment that carries one (#19423). These alerts name a payment that stays `VALIDATED`:

| State | What is known | Alert |
|---|---|---|
| `held` | The marker is set and no answer was finished. The scheme may have the payment. | `SepaPaymentDispatchHeld`, and `SepaPaymentDispatchHeldMore` for each further case |
| `unknown` | An earlier release validated it and kept no marker. **It may have been sent.** | `SepaPaymentDispatchUnknown` |
| `unsent` | The marker is empty and this release validated it. It never left. | `SepaPaymentNotSubmitted`, only while submission is switched on |

```sql
-- sepa-payment-db, read-only.
SELECT payment_id, end_to_end_id, amount, currency, scheme_dispatched_at, scheme_verdict,
       scheme_reason_code, scheme_dispatch_tracked, updated_at,
       CASE WHEN scheme_dispatched_at IS NOT NULL THEN 'held'
            WHEN scheme_dispatch_tracked IS NOT TRUE THEN 'unknown'
            ELSE 'unsent' END AS dispatch_state
FROM sepa_payments
WHERE status = 'VALIDATED'
ORDER BY coalesce(scheme_dispatched_at, updated_at)
LIMIT 50;
```

### SEPA payment held before the scheme's answer

While a payment is `held` or `unknown`, the API answers 409 to a cancel or a reject, because either would
tell the customer that a payment failed which may have been paid. A `PROCESSING` payment cannot be rejected
either: the scheme accepted it, so it is booked, or returned by a pacs.004. Do not work around it.

For an `unknown` payment first read "Payments validated by an earlier release" below.

**Step H1: ask the scheme.** The credit-transfer interface has no status query and does not recognise a
repeated message, so sending again is never a way to find out. Use the scheme's settlement report or its
operator, and search by `end_to_end_id`, amount and date. If `scheme_verdict` is already set, the answer is
known: skip to H3.

- "Not in the report yet" is not evidence. Only a report that covers the whole period after
  `scheme_dispatched_at` (for `unknown`, after the payment was created), or the operator's written answer,
  proves that the scheme has no such payment.
- A pacs.004 return for the payment proves that it was accepted. Record the acceptance first, finish the
  payment, then submit the return again.

**Step H2: record the answer (four-eyes).** Open a ticket with the payment id, the scheme's evidence, the
approver and the executor (two different people). Run exactly one of these statements as the application
owner and expect `UPDATE 1`. On `UPDATE 0` stop and read the row again.

```sql
-- (a) The scheme ACCEPTED it. Use the scheme's acceptance time: the debit is value-dated from it.
UPDATE sepa_payments
SET scheme_dispatched_at = '<acceptance time, with zone>', scheme_verdict = 'ACCEPTED'
WHERE payment_id = '<paymentId>' AND status = 'VALIDATED' AND scheme_verdict IS NULL
  AND (scheme_dispatched_at < now() - interval '15 minutes'
       OR (scheme_dispatched_at IS NULL AND scheme_dispatch_tracked IS NOT TRUE));

-- (b) The scheme REJECTED it. The code is the reason in its answer, for example AC04.
UPDATE sepa_payments
SET scheme_dispatched_at = coalesce(scheme_dispatched_at, '<rejection time, with zone>'),
    scheme_verdict = 'REJECTED', scheme_reason_code = '<code>'
WHERE payment_id = '<paymentId>' AND status = 'VALIDATED' AND scheme_verdict IS NULL
  AND (scheme_dispatched_at < now() - interval '15 minutes'
       OR (scheme_dispatched_at IS NULL AND scheme_dispatch_tracked IS NOT TRUE));

-- (c) The scheme PROVABLY has no such payment. This allows it to be sent.
UPDATE sepa_payments
SET scheme_dispatched_at = NULL, scheme_dispatch_tracked = TRUE
WHERE payment_id = '<paymentId>' AND status = 'VALIDATED' AND scheme_verdict IS NULL
  AND (scheme_dispatched_at < now() - interval '15 minutes'
       OR (scheme_dispatched_at IS NULL AND scheme_dispatch_tracked IS NOT TRUE));
```

The 15 minutes keep the statement away from an attempt that is still running. Never use (c) because a
payment is old or because the customer asks. Each payment needs its own evidence; the only exception is the
evidence rule for the switched-off window below.
After (c) the payment can also be cancelled instead of sent.

**Step H3: finish the payment.** Re-drive it as in "SEPA payment outbound booking" below (the reset to just
before `SubmitToScheme`). With a recorded answer the activity books or rejects without calling the scheme,
even when submission is switched off. After (c) it submits once. Temporal keeps a finished workflow for 7
days; for an older payment start a new run, which screens the payment again first:

```bash
$T workflow start --workflow-id "sepa-payment-$ID" --task-queue openbank-sepa-payment \
  --type SepaPaymentWorkflow --input "\"$ID\""
```

Then confirm the status, and for an accepted payment that `booking_proven_at` is set. If the new screening
does not clear the payment, it stays held: an accepted payment then needs finance and compliance, not a
third run.

### SEPA payment not sent to the scheme

Submission is switched on, and either the gateway was unreachable, its circuit breaker was open, or no worker
finished the submission within its 10 minutes (the workflow then ended as failed). Nothing left, so
the payment can be sent or cancelled. Fix the cause, then re-drive as in step H3. The service does not export
this state while `SEPA_SCHEME_SUBMISSION_ENABLED` is off, so the alert is silent during a deliberate stop.
`openbank_payment_scheme_submission_enabled{rail="SEPA"}` shows the switch.

### SEPA debtor account check before submission

A payment is sent only after account-service answered `standing.mayDebit: true` for its debtor account. Never
work around the check by changing a payment row.

- **`SepaDebtorStandingUnavailable`**: payments are waiting. Check that account-service is up and answers from
  the `payments` namespace, then its logs for authorization errors and for restriction coverage that could not be
  verified (it answers `ACCOUNT_RESTRICTION_UNKNOWN` then). Waiting payments continue by themselves if the answer
  returns within about 7 minutes of their first attempt.
- **`SepaDebtorStandingGivenUp`**: some payments ended `REJECTED` with `TECHNICAL_ERROR`. They were neither sent
  nor booked. Restore account-service as above. The payer submits a new payment; a rejected one cannot be resumed.
  This finds them, read-only:

  ```sql
  SELECT payment_id, updated_at FROM sepa_payments
  WHERE status = 'REJECTED' AND reject_reason = 'TECHNICAL_ERROR'
    AND reject_detail LIKE '%required check did not complete%' ORDER BY updated_at DESC LIMIT 50;
  ```

- The payer is told by a Temporal run of its own, `sepa-failed-notice-<payment id>`, which repeats for 7 days, so
  the notice goes out once account-service is back. An open run of that name is not a stuck payment.
- **`SepaRejectionNoticeFailing`**: those runs keep failing. `owner_unavailable`: restore account-service.
  `not_published`: the broker does not take the request; check it and the service's write access to
  `openbank.notification.requests`. The runs then finish by themselves.
- **`SepaRejectionNoticeNotScheduled`**: Temporal did not take a run, and nothing repeats that. The log line
  "the notice to its customer could not be scheduled" names the payment. Once Temporal answers, start the run. The
  id allows one run per payment:

  ```bash
  temporal workflow start --type SepaCustomerNoticeWorkflow --task-queue openbank-sepa-payment-notices \
    --workflow-id "sepa-failed-notice-$PAYMENT_ID" --id-reuse-policy RejectDuplicate --input "\"$PAYMENT_ID\""
  ```

- Do not tell a customer why the account may not be debited.

#### Order of deployment

Keep `SEPA_SCHEME_SUBMISSION_ENABLED=false` until step 4. While it is off the check is not reached: payments are
validated and wait, whatever account-service would answer.

1. **account-service first**: the running release returns `standing`, and its policy allows
   `service-account-openbank-services` the action `account.read` (rule `service-backend-account-m2m` in the
   `account-opa-bundle` that the running pod has loaded). Its answer for an active account must be
   `mayDebit: true`, not `ACCOUNT_RESTRICTION_UNKNOWN`. In the sandbox this needs #20383 live. Do not deploy
   step 3 before that.
2. **Then the write access** of sepa-payment to `openbank.notification.requests`.
3. **Then this release**, on every pod.
4. **Then switch submission on**, with one payment first. Its check must count as `may_debit` in
   `openbank_payment_debtor_standing_checks_total{rail="SEPA"}`, and `unavailable` must not rise.

If submission is on before step 1 is complete, account-service refuses the read or answers without a standing.
That is no answer, so nothing is sent and **every** payment ends `REJECTED` with
`TECHNICAL_ERROR` after about 7 minutes. Switch submission off, complete step 1, then start at step 4 again. The
rejected payments are not resumed; their payers are told once the account can be read.

### Deploying the first release with the marker

A release without the marker neither sets nor reads it. One of its pods could submit a payment that a new pod
has already claimed. So submission is off in both releases while they run together, in three ordered changes:

1. **Switch submission off** (`SEPA_SCHEME_SUBMISSION_ENABLED=false`) on the running release. Wait until the
   rollout is complete and the last pod that had it on is gone. Record that time in UTC, with the rollout
   status as evidence: the **off time**. Do not merge step 2 before.
2. **Deploy the release with the marker**, still switched off. A mixed canary and an automatic rollback cannot
   send. Wait until no pod of the earlier release is left.
3. **Switch submission on** in its own change. Record the time it is merged: the **on time**. Both versions of
   this rollout know the marker, so they may run together.

Payments that customers order in between are validated and wait. Afterwards move them on as described in
"Payments validated while submission was off".

**Before a rollback** to a release without the marker, switch submission off first (step 1) and wait for
the same evidence. Keep it off until the release with the marker runs again, because submission relies on the
marker. Resolve every `held` payment (H1 to H3) before submission is switched on again.

**Before a rollback** of the release with the debtor account check, switch submission off first (step 1) and keep
it off until the release with the check runs again, because submission relies on the check. The reject reasons
`DEBTOR_ACCOUNT_BLOCKED` and `BENEFICIARY_ACCOUNT_CLOSED` need that release. If this query finds a row, fix
forward instead:

```sql
SELECT reject_reason, count(*) FROM sepa_payments
WHERE reject_reason IN ('DEBTOR_ACCOUNT_BLOCKED', 'BENEFICIARY_ACCOUNT_CLOSED') GROUP BY reject_reason;
```

Open customer notices have a queue of their own. They wait there and continue when the release with the check
runs again.

### Payments validated by an earlier release

These are the payments that were `VALIDATED` when the marker arrived, plus those that pods of the earlier
release validated during step 2. `SepaPaymentDispatchUnknown` reports them until each is resolved.

**Evidence rule.** A payment is sent only after it was validated. So a payment validated after the off time,
and before the on time, was never sent and needs no scheme report. The margin of 10 minutes covers an attempt
that was already running. Every other `unknown` payment needs the scheme's evidence (H1 to H3).

`updated_at` of a `VALIDATED` row is the time of its validation. With the ticket and the second person of
step H2, and the evidence of both times on the ticket:

```sql
-- sepa-payment-db. First list them, then run the UPDATE and compare the number of rows.
SELECT payment_id, updated_at FROM sepa_payments
WHERE status = 'VALIDATED' AND scheme_dispatched_at IS NULL AND scheme_dispatch_tracked IS NOT TRUE
  AND updated_at > timestamptz '<off time, UTC>' + interval '10 minutes'
  AND updated_at < timestamptz '<on time, UTC>';

UPDATE sepa_payments SET scheme_dispatch_tracked = TRUE
WHERE status = 'VALIDATED' AND scheme_dispatched_at IS NULL AND scheme_dispatch_tracked IS NOT TRUE
  AND updated_at > timestamptz '<off time, UTC>' + interval '10 minutes'
  AND updated_at < timestamptz '<on time, UTC>';
```

If the off time cannot be proven, the rule does not apply to any payment.

### Payments validated while submission was off

Their workflows have ended, so switching submission on does not send them. After step 3 they are `unsent`, and
`SepaPaymentNotSubmitted` fires for those older than an hour. First apply the evidence rule above, then list
them:

```sql
SELECT payment_id, updated_at FROM sepa_payments
WHERE status = 'VALIDATED' AND scheme_dispatched_at IS NULL AND scheme_dispatch_tracked
ORDER BY updated_at;
```

Re-drive one payment as in step H3 and check that it completes. Then do the rest in small batches. A payment
re-driven twice is still sent once, because the second attempt loses the claim. Keep the window short: a
payment that waited past its execution date needs the customer's agreement before it is sent, or is cancelled.

## 0. Which payment, and which answer did it get

```promql
# Which outcome is accumulating (attempts, not unique payments):
sum by (rail, outcome) (increase(openbank_payment_unsettled_total{rail=~"SEPA|DOMESTIC_CZK|SWIFT"}[1h]))
```

Find the payments behind the age (read-only). SEPA, on `sepa-payment-db`:

```bash
kubectl cnpg psql sepa-payment-db -n payments -- -d openbank_sepa_payment
```

```sql
-- Outbound bookings still open, oldest first.
SELECT payment_id, status, payment_type, amount, currency, booking_first_due_at,
       now() - booking_first_due_at AS waiting, transaction_id
FROM sepa_payments
WHERE booking_first_due_at IS NOT NULL AND booking_proven_at IS NULL
ORDER BY booking_first_due_at
LIMIT 20;

-- Returns whose reversal is unproven, oldest first.
SELECT payment_id, status, return_first_received_at, now() - return_first_received_at AS waiting,
       return_unresolved_cause, return_original_transaction_id, return_reason_code
FROM sepa_payments
WHERE return_first_received_at IS NOT NULL AND return_resolved_at IS NULL
ORDER BY return_first_received_at
LIMIT 20;
```

Domestic, on `domestic-payment-db`:

```bash
kubectl cnpg psql domestic-payment-db -n payments -- -d openbank_domestic_payment
```

```sql
SELECT payment_id, status, amount, currency, booking_first_due_at,
       now() - booking_first_due_at AS waiting
FROM domestic_payments
WHERE booking_first_due_at IS NOT NULL AND booking_proven_at IS NULL
ORDER BY booking_first_due_at
LIMIT 20;
```

SWIFT, on `swift-service-db`:

```bash
kubectl cnpg psql swift-service-db -n payments -- -d openbank_swift
```

```sql
-- amount_minor_units is in the currency's minor units (12.34 EUR = 1234).
SELECT id AS message_id, status, message_type, currency, amount_minor_units, value_date,
       ordering_customer_account_id, booking_first_due_at, now() - booking_first_due_at AS waiting
FROM swift_messages
WHERE message_type = 'MT103' AND booking_first_due_at IS NOT NULL AND booking_proven_at IS NULL
ORDER BY booking_first_due_at
LIMIT 20;
```

The gauge reads the same set (MT103, any status), so a message an operator acknowledged or rejected
still counts. A SWIFT row with `ordering_customer_account_id IS NULL` never called transaction-service, and the
counter does not count it. Neither does a stored value date that no longer parses. Both hold the clock
open, so the age alert is the only thing that sees them. Step 1 then finds no row.

**`DOMESTIC_CZK` with `payee-lookup-unavailable` or `payee-unresolved`:** go to "In-house payment whose
payee is not resolved" in section 3. The label describes one attempt. It does not prove that nothing is
booked: an earlier attempt, or a pod of an older version, may have booked under the same key. Step 1 decides.

## 1. Query transaction-service by key

transaction-service has no REST lookup by idempotency key, so read its database. Read-only:

```bash
kubectl cnpg psql transaction-db -n payments -- -d openbank_transactions
```

```sql
\set key 'sepa-settlement-<paymentId>'   -- or sepa-reversal-<paymentId> / domestic-settlement-<paymentId> / swift-settlement-<messageId>
SELECT t.id, t.status, t.type, t.source_account_id, t.target_account_id, t.amount, t.currency_code,
       t.rail, t.instruction_type, t.value_date, t.booking_date, t.completed_at, t.failure_reason
FROM transaction_idempotency_keys k
JOIN transactions t ON t.id = k.transaction_id AND t.booking_date = k.booking_date
WHERE k.idempotency_key = :'key';
```

Compare the row with the payment row from step 0. The rail sends:

| Rail | type | source | target | rail | instructionType |
|---|---|---|---|---|---|
| sepa-payment | `TRANSFER` | `debtor_account_id` | none | `SEPA_CT` (SCT) / `SEPA_INST` (SCT_INST) | `ONE_OFF` |
| domestic-payment | `DEBIT` | `debtor_account_id` | payee account for an in-house payee (never none), else none | `DOMESTIC` | `ONE_OFF` |
| swift-service | `DEBIT` | `ordering_customer_account_id` | none | `SWIFT` | `ONE_OFF` |

Amount and currency must equal the payment's exactly (for SWIFT, `amount_minor_units` divided by the
currency's minor-unit factor); `value_date` may legitimately be later.

## 2. Decide

| What step 1 returned | Meaning | Remedy |
|---|---|---|
| No row | The call never landed (transport error, timeout). | **Re-drive** (section 3). |
| `COMPLETED`, every field matches | Booked; the answer was lost or arrived after the adapter gave up. | **Re-drive**: the replay is a matched 201 and closes the clock. |
| `PENDING` / `PROCESSING` | transaction-service has not finished. | Wait for it; re-drive once it is `COMPLETED`. |
| `COMPLETED`, money matches but `rail` / `instruction_type` differ | A booking made before strict matching (historical `SEPA_CT` for SCT_INST, null instruction type). The money is right. | **Reconcile**: record it as booked (section 4). Do not reverse. |
| `COMPLETED`, account, amount or currency differ | The key carries a different booking. The ledger is wrong. | **Reverse** that transaction (section 4), then reconcile. Never rebook under a new key without finance sign-off. |
| `FAILED` | A definitive refusal (blocked account, cover). It is replayed forever. | **Reconcile** with finance: the money has left via the scheme, so the debit has to be booked by a correction. Retrying achieves nothing. |
| `REVERSED` | Someone already reversed it. | Find who and why before any further action. |

## 3. Re-drive

**A re-drive is pointless until step 2 has dealt with a stored `FAILED` or mismatched answer.** The
re-drive sends the same key, and transaction-service answers a known key from the stored row without
reading the body. A key that holds `FAILED`, or a `COMPLETED` row that does not match, comes back the
same on every re-drive, and the clock stays open. Re-drive only for "No row", for a matching
`COMPLETED` row, or for a `PENDING`/`PROCESSING` row that has since completed. For `FAILED` and
mismatch rows, step 4 is the remedy, not a re-drive.

**A Temporal retry is also a re-drive.** `SubmitToScheme` re-enters for a held payment with an open
clock, so if the activity is retried for any reason (a worker restart or timeout after the PROCESSING
write: up to 3 attempts within 10 minutes), settlement is called again on its own, under the same
key, with the value date pinned to the acceptance date. Expect `openbank_payment_unsettled_total` to
count those attempts as well.

### SEPA payment outbound booking

Nothing retries a held SEPA booking on its own. The re-drive is a Temporal reset of the payment's
workflow to just before `SubmitToScheme`. That activity re-enters for a `PROCESSING` payment with an
open booking clock and calls settlement again under the same key (it never resubmits to the scheme,
and a `PROCESSING` row with no tracked clock is never touched).

```bash
ID=<paymentId>
T="kubectl -n temporal exec deploy/temporal-admintools -- temporal --address temporal-frontend.temporal.svc.cluster.local:7233 --namespace openbank-payments"
# The WorkflowTaskCompleted event that scheduled SubmitToScheme:
EVENT=$($T workflow show --workflow-id "sepa-payment-$ID" --output json \
  | jq -r '.events as $e | range(1; $e|length) as $i
      | select(($e[$i].eventType|tostring|test("ACTIVITY_TASK_SCHEDULED|ActivityTaskScheduled"))
               and $e[$i].activityTaskScheduledEventAttributes.activityType.name == "SubmitToScheme")
      | $e[$i-1].eventId')
echo "reset to event $EVENT"   # must be one number; stop if it is empty
$T workflow reset --workflow-id "sepa-payment-$ID" --event-id "$EVENT" --reason "#13623 re-drive settlement"
```

Then confirm in `sepa-payment-db` that `booking_proven_at` is set and the status is `COMPLETED`. If it
is still `PROCESSING`, `openbank_payment_unsettled_total` grew again and step 2 applies.

### SEPA payment refund (reversal)

A return whose reversal was unproven (409, 202, timeout, no id) stays out of `RETURNED`, keeps its
return intent, and answered the sender 503. Re-drive it by submitting the **same** pacs.004 again
(same `OrgnlEndToEndId`). The stored intent, original transaction id and `sepa-reversal-<paymentId>`
key are reused; a resubmission never replaces them.

```bash
kubectl -n payments port-forward svc/sepa-payment-service 8115:8115 &
curl -sS -X POST http://localhost:8115/api/v1/sepa-payments/returns \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/xml' \
  --data-binary @original-pacs004.xml
```

`$TOKEN` is a `ROLE_API`/`ROLE_ADMIN` token. 200 with `RETURNED` closes it. 503 means it is still
unproven. Go back to step 1 with the reversal key. `return_unresolved_cause =
UNRESOLVED_ORIGINAL_TRANSACTION` means the outbound booking itself was never proven: settle that first
(the section above), then resubmit the return.

### Domestic payment outbound booking

While the workflow is running, Temporal is already retrying every 5 minutes under the same key. Look
at what it gets back:

```bash
$T workflow describe --workflow-id "domestic-payment-$ID"   # pending SettlePayment: attempt + last failure
```

Fix the cause (step 2), and the next attempt completes. Once the workflow has **failed** (7-day
schedule-to-close), reset it to just before `SettlePayment`. That activity is re-entrant for
`SENT_TO_CLEARING` and does not resubmit to clearing:

```bash
EVENT=$($T workflow show --workflow-id "domestic-payment-$ID" --output json \
  | jq -r '.events as $e | range(1; $e|length) as $i
      | select(($e[$i].eventType|tostring|test("ACTIVITY_TASK_SCHEDULED|ActivityTaskScheduled"))
               and $e[$i].activityTaskScheduledEventAttributes.activityType.name == "SettlePayment")
      | $e[$i-1].eventId' | tail -1)
$T workflow reset --workflow-id "domestic-payment-$ID" --event-id "$EVENT" --reason "#13623 re-drive settlement"
```

### In-house payment whose payee is not resolved

An in-house payment (`OWN_ACCOUNTS`, `INTERNAL_CLIENT`) is rejected before submission when its payee does
not exist, so it never gets here. One that did get here either could not be checked at that point
(account-service was down) or lost its payee account afterwards.

**P1 — find the payments and the answer of each.** The metric is an aggregate. Take the open in-house rows
from step 0 (add `AND transfer_scope IN ('OWN_ACCOUNTS', 'INTERNAL_CLIENT')`) and describe the workflow of
each one (`$T` as defined in the SEPA section):

```bash
$T workflow describe --workflow-id "domestic-payment-$ID"
```

| Last failure of the pending `SettlePayment` | Outcome | What to do |
|---|---|---|
| `account-service did not resolve the payee` | `payee-lookup-unavailable` | account-service gave no usable answer. A 404 without the code `ACCOUNT_NOT_FOUND` (wrong route, gateway) counts as that too. Restore it. The next retry completes the payment. Do not reject it. |
| `settlement attempt failed (TimeoutException)` | none | account-service or transaction-service did not answer within 8 seconds. Check both. The attempt may have booked, so run P2. Do not reject it because of a timeout. |
| `the payee's account does not exist`, or `denote no issuable account` | `payee-unresolved` | Continue with P2. |

P2 and P3 need these columns. Read-only, on `domestic-payment-db`:

```sql
SELECT status, transfer_scope, debtor_account_id, creditor_bank_code, creditor_account_number
FROM domestic_payments WHERE payment_id = '<paymentId>';
```

**P2 — run step 1 for `domestic-settlement-<paymentId>`.**

- **No row:** continue with P3.
- **A row with a `target_account_id`, or one that is not `COMPLETED`:** use the table in step 2. Do not reject.
- **A `COMPLETED` row without a `target_account_id`:** the payer was debited and nobody was credited. Waiting
  does not help, because the key answers with this booking forever and it never matches. Do not reject. With
  finance's agreement on a ticket:
  1. **Reverse** it (section 4). This puts the money back on the payer's account. The key stays used, so no
     retry can book the payment again.
  2. Read the payment's `status` again (query above).
     - `SENT_TO_CLEARING`: set it to `RETURNED`, with the call in P4 and the body
       `{"targetStatus":"RETURNED"}`. This is the final status for money that left the payer and came back.
       The workflow ends at its next attempt.
     - `SETTLED` (booked by a version before #19345): **stop here and escalate** to the domestic rail owner
       and finance. `SETTLED` is final, no transition leaves it, and the payment keeps saying that it was
       paid. Do not edit the row by hand.
  3. The payee has received nothing and this payment will never pay them. Only a new payment ordered by the
     payer does. Have the payer told: this service sends no notification for `RETURNED`.
  4. Continue with "Closing a corrected payment".

**P3 — confirm that the account is really absent.** account-service finds an account by `account_number`, which
holds the whole IBAN. The column `iban` is never filled, so do not use it. Read-only, on `accounts-db`:

```bash
kubectl cnpg psql accounts-db -n accounts -- -d openbank_accounts
```

```sql
-- a) Control: the payer's account, which exists (debtor_account_id of the payment).
SELECT id, status, substr(account_number, 5) AS coordinates FROM accounts WHERE id = '<debtor_account_id>';

-- b) Run this twice: first with the coordinates that a) returned, then with the payee's.
--    The payee's come from the payment row: bank code (4 digits), prefix (6) and number (10), zero-padded.
SELECT id, status FROM accounts WHERE substr(account_number, 5) = '<bankCode><prefix><number>';
```

- **a) returns no row, or b) does not find the payer's account:** the check itself does not work (wrong
  database, role or format). **Stop. Do not reject.**
- **b) finds the payee's account, in any status:** it exists. Do not reject, find out why the lookup does not
  find it.
- **b) finds the payer's account and not the payee's:** the account is absent. Continue with P4.

**P4 — reject it, with finance's agreement on a ticket,** because the payment has passed the scheme step.
The caller needs `ROLE_OPERATOR`, `ROLE_ADMIN` or `ROLE_PAYMENTS`. `rejectReason` is mandatory. The customer
can see `rejectDetail`, so keep the ticket number and internal remarks out of it.

```bash
kubectl -n payments port-forward svc/domestic-payment 8116:8116 &
curl -sS -X PATCH "http://localhost:8116/api/v1/domestic-payments/$ID/status" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"targetStatus":"REJECTED","rejectReason":"INVALID_ACCOUNT_NUMBER","rejectDetail":"payee account does not exist"}'
```

The action is marked four-eyes but not enforced on this service yet. If it answers 202 `PENDING_APPROVAL`,
a different operator approves it at `/api/v1/domestic-payments/approvals/<approvalId>` and the maker
repeats the call with `X-Approval-Id`, as in section 4.

**P5 — run step 1 again. This is not optional.** The status change does not cancel an attempt already in
flight, and that attempt can still book the money of a payment that now reads `REJECTED`. Wait until
`workflow describe` shows that the workflow is no longer running and at least 10 minutes have passed since
P4 (the limit of one attempt). Then run step 1:

- **No row:** nothing was booked. Continue with "Closing a corrected payment".
- **A row that is not `COMPLETED`:** `PENDING` or `PROCESSING` is not final, so repeat this step. `FAILED`
  booked nothing: treat it as no row. `REVERSED` has already been reversed: check that it was this ticket.
- **A `COMPLETED` row without a `target_account_id`:** the payer was debited. **Reverse** it (section 4) and
  record it on the ticket. The payment stays `REJECTED`.
- **A `COMPLETED` row with a `target_account_id`:** the payee was paid on a payment that now reads `REJECTED`, and
  `REJECTED` is final. Outside branch mode the reverse API refuses that booking (section 4).
  **Stop and escalate** to finance and the domestic rail owner.

Never book the debit by hand.

**After the rollout of #19345 — look for one-sided bookings.** Pods of the older version book an unresolved
in-house payee without a target until the last of them is gone. Once the rollout is complete, run this
read-only check. First on `transaction-db`:

```sql
SELECT replace(k.idempotency_key, 'domestic-settlement-', '') AS payment_id, t.id, t.status, t.initiated_at
FROM transaction_idempotency_keys k
JOIN transactions t ON t.id = k.transaction_id AND t.booking_date = k.booking_date
WHERE k.idempotency_key LIKE 'domestic-settlement-%' AND t.target_account_id IS NULL
  AND t.status = 'COMPLETED'
  AND t.initiated_at >= '<start of the period to check>';
```

External payments are in that list too, and are correct. Then on `domestic-payment-db`:

```sql
SELECT payment_id, status, transfer_scope FROM domestic_payments
WHERE transfer_scope IN ('OWN_ACCOUNTS', 'INTERNAL_CLIENT') AND payment_id IN (<the payment ids above>);
```

Every row here is a payment that debited the payer and credited nobody. Follow the third case of P2 for each.
Start the period before the rollout to find older cases as well.

### SWIFT outbound booking

**swift-service re-drives a held booking on its own (#13686).** It books once, right after scheme
acceptance; if that is unproven, `SwiftSettlementRedriveScheduler` (every 60 s) calls transaction-service
again for each MT103 that is `SENT` with an open clock and at least 2 minutes old. Same key, request
rebuilt from the stored message (the value date is the MT103's 32A date, never today's), and it never
resubmits to the scheme. Each message is claimed with a token and a 2-minute lease by one conditional
UPDATE, so two pods or an overlapping tick make one call, not two. An unproven attempt backs off
`min(2m * 2^(n-1), 1h)`; after 10 attempts (about 6h) it is **exhausted**: no longer retried,
`openbank_payment_unsettled_total{rail="SWIFT",outcome="redrive-exhausted"}` increments, and the clock
stays open, so this alert keeps firing. A transport blip is normally booked before the alert's 30m.

**The alert can fire while the re-drive is still live.** 10 attempts span about 6 hours and the alert
fires at 30 minutes, so for most of that window the sweep is still calling transaction-service under
`swift-settlement-<messageId>`. Booking or reversing by hand, or under any other key, while it is live
races the sweep and can debit the customer twice. So **step 1 for SWIFT is always the stop below**,
before step 1 of the shared procedure and before any manual action.

**Step S1 — stop the re-drive for this message (four-eyes, before anything else).** Open a ticket
recording the message id, why it is stopped, the approver and the executor (two different people). The
approver reviews the statement and the ticket; the executor runs it and pastes the result into the
ticket. It refuses a message whose re-drive holds a live claim: `UPDATE 0` means a call is in flight.
Wait for the lease to pass (2 minutes) and run it again. Never act by hand on `UPDATE 0`.

```sql
-- swift-service-db, as the application owner. Expect UPDATE 1.
UPDATE swift_messages
SET booking_redrive_stopped_at = now(),
    booking_redrive_stop_reason = '<ticket> approver=<name> executor=<name>'
WHERE id = '<messageId>' AND booking_redrive_stopped_at IS NULL
  AND (booking_redrive_claimed_until IS NULL OR booking_redrive_claimed_until < now());

-- Then confirm: stopped, no live claim. Only now go on to the shared steps.
SELECT booking_redrive_stopped_at, booking_redrive_stop_reason, booking_redrive_claim,
       booking_redrive_claimed_until, now() AS checked_at
FROM swift_messages WHERE id = '<messageId>';
```

A stopped message is never claimed by the sweep again. Its booking clock stays open, so the alert keeps
firing until the message is closed as in "Closing a corrected payment".

**The stop does not cancel a call already in flight.** A re-drive that stalled past its 2-minute lease
lets the stop succeed while its transaction-service call is still running, and that call can still
book (its proof is then recorded and counted as `outcome="late-completion"`). So, after S1:

- **Step S2 — read transaction-service for `swift-settlement-<messageId>`** (step 1's query). If a row
  exists, **reconcile from that row and never book**. Re-read it after any wait; a late completion can
  appear minutes after the stop.
- **Any manual booking MUST use the same idempotency key, `swift-settlement-<messageId>`.** Never a new
  key, never a ledger adjustment that bypasses transaction-service's dedup. With the same key a stalled
  re-drive and the manual booking resolve to one transaction; with any other key the customer is debited
  twice.

**Step S3 (only when no debit is owed) — four-eyes waive.** For a message rejected after ACSC, or
otherwise owed no booking (confirmed with finance), close the obligation instead of leaving the alert
firing forever. Same ticket discipline as S1: the approver signs off the ticket, then a different person
executes. Run it only after S1 and S2 found no transaction row. A waived message leaves the age gauge and
`SwiftBookingUnsettled`, and the sweep never claims it.

```sql
-- swift-service-db, as the application owner. Expect UPDATE 1.
UPDATE swift_messages
SET booking_waived_at = now(),
    booking_waive_reason = '<ticket>: <why no debit is owed>',
    booking_waive_approver = '<approver name>'
WHERE id = '<messageId>' AND booking_proven_at IS NULL AND booking_waived_at IS NULL
  AND booking_redrive_stopped_at IS NOT NULL
  AND (booking_redrive_claimed_until IS NULL OR booking_redrive_claimed_until < now());
```

A waiver requires all three evidence fields to be present and reason/approver to be nonblank; a partial NULL triple is rejected by PostgreSQL.

A validated late answer after ACK/REJECT records proof while preserving that business decision and emits no COMPLETED status event. The `late-completion` outcome still requires reconciliation of the same-key transaction.

A waive is not a booking proof: `booking_proven_at` stays null, and the record of why sits in the row.
If a transaction row for the key appears later (a late completion), reconcile it with finance; the waive
is then wrong and must be reviewed on the same ticket.

What the re-drive does **not** cover:

- a message an operator already acknowledged or rejected (it is no longer `SENT`). `ack`/`reject` also
  stop its re-drive, and answer 409 while a re-drive holds a live claim: retry after the 2-minute lease;
- a stored `FAILED` or mismatched answer, which comes back the same on every attempt and exhausts;
- a message with no `ordering_customer_account_id` or an unparseable value date, which never calls
  transaction-service and exhausts too.

Where the re-drive stands, on `swift-service-db` (read-only):

```sql
SELECT id AS message_id, status, booking_redrive_attempts, booking_redrive_next_at,
       booking_redrive_claimed_until, booking_redrive_exhausted_at, booking_redrive_stopped_at
FROM swift_messages
WHERE message_type = 'MT103' AND booking_first_due_at IS NOT NULL AND booking_proven_at IS NULL
ORDER BY booking_first_due_at
LIMIT 20;
```

If the sweep itself is down, `WorkflowLivenessStale{workflow="swift-settlement-redrive"}` fires; it is
switched by `SWIFT_SETTLEMENT_REDRIVE_ENABLED` (default `true`).

Then the remedy depends on step 1:

| Step 1 for `swift-settlement-<messageId>` | Remedy |
|---|---|
| No row, re-drive still counting | Wait: the next attempt is at `booking_redrive_next_at`. If transaction-service is down, fix that first. |
| No row, exhausted (the cause was an outage, now fixed) | **Re-drive** with the command below. |
| No row, no `ordering_customer_account_id` / unparseable value date | Nothing can be sent in-band. After S1 and S2, escalate to finance: the MT103 has left, so the debit is booked by hand through transaction-service **under `swift-settlement-<messageId>`** (never another key), and the message is closed as below ("Closing a corrected payment"). Fix the data cause so the next message does not repeat it. |
| `COMPLETED`, every field matches | The next attempt replays it as a matched 201 and closes the clock. If exhausted, **re-drive** with the command below. |
| `COMPLETED`, money differs / `FAILED` | Do not re-drive. Same as the shared table in step 2: **reverse** a wrong booking, or a finance correction for `FAILED`. |

**Re-drive command (exhausted message).** Four-eyes, like the stop: a ticket records the message id,
the step 1 result that justifies it, the approver and the executor (two different people), and the
executor runs the statement only after the approver has signed off on the ticket. Never re-arm a stopped
message: a stop means someone is remediating it by hand (one exception, with its own checks:
[MT103 held after a possible scheme send](../../openbank-swift-service/src/main/resources/docs/05-operations.en.md#mt103-held-after-a-possible-scheme-send)). This re-arms the sweep's bookkeeping for one message and
touches nothing else: never `booking_first_due_at`, `booking_proven_at` or `booking_transaction_id`,
and never a message another pod holds. The sweep then picks it up within a minute, under the same key.

```sql
-- swift-service-db, as the application owner. Expect UPDATE 1; UPDATE 0 means not eligible: stop.
UPDATE swift_messages
SET booking_redrive_attempts = 0, booking_redrive_next_at = NULL, booking_redrive_exhausted_at = NULL
WHERE id = '<messageId>' AND message_type = 'MT103' AND status = 'SENT'
  AND booking_first_due_at IS NOT NULL AND booking_proven_at IS NULL
  AND booking_redrive_exhausted_at IS NOT NULL AND booking_redrive_claim IS NULL
  AND booking_redrive_stopped_at IS NULL;
```

Confirm a minute or two later that `booking_proven_at` is set and the status is `COMPLETED`. If it is
counting attempts again, step 1 changed: go back to it.

Do **not** use `ack` or `reject` to make the alert stop: they do not touch the booking clock, so the
alert keeps firing, and a `REJECTED` status on a message the scheme accepted misstates what happened.

## 4. Reverse, reconcile

**Reverse** a wrong booking through transaction-service. `transaction.reverse` is four-eyes, which
takes three calls by two different operators. Approving alone does not execute anything: the maker
must repeat the original call.

```bash
kubectl -n payments port-forward svc/transaction-service 8102:8102 &
TX=<transactionId>
BODY='{"idempotencyKey":"ops-reverse-'$TX'","reason":"#13623 booking does not match payment <paymentId>"}'

# 1. Maker (ROLE_OPERATOR). Answers 202 {"status":"PENDING_APPROVAL","approvalId":"..."}.
curl -sS -X POST "http://localhost:8102/api/v1/transactions/$TX/reverse" \
  -H "Authorization: Bearer $MAKER_TOKEN" -H 'Content-Type: application/json' -d "$BODY"
APPROVAL=<approvalId from the 202>

# 2. Checker (a DIFFERENT ROLE_OPERATOR/ROLE_ADMIN principal). First confirm it is still pending,
#    and that it is the reversal of this transaction:
curl -sS "http://localhost:8102/api/v1/transactions/approvals" -H "Authorization: Bearer $CHECKER_TOKEN" \
  | jq --arg id "$APPROVAL" '.[] | select(.id == $id) | {id, action, resourceId, status, makerId}'
#    expect: action "transaction.reverse", resourceId "$TX", status "PENDING". Then approve:
curl -sS -X PATCH "http://localhost:8102/api/v1/transactions/approvals/$APPROVAL" \
  -H "Authorization: Bearer $CHECKER_TOKEN" -H 'Content-Type: application/json' -d '{"approve":true}'

# 3. Maker repeats the SAME call (same body) with the approval id. Only this executes the reversal.
curl -sS -X POST "http://localhost:8102/api/v1/transactions/$TX/reverse" \
  -H "Authorization: Bearer $MAKER_TOKEN" -H "X-Approval-Id: $APPROVAL" \
  -H 'Content-Type: application/json' -d "$BODY"
```

The checker's own token cannot approve its own request (`SelfApprovalNotAllowedException`). The
approval expires after 24h. The pending list shows only `PENDING`, so once it is approved the id
leaves the list. To prove a reversal has **not** executed yet (approved, step 3 not run), read
transaction-db:

```sql
-- No row: not executed. A REVERSAL row: executed, and the original moves to REVERSED.
SELECT t.id, t.type, t.status, t.completed_at
FROM transaction_idempotency_keys k JOIN transactions t ON t.id = k.transaction_id
WHERE k.idempotency_key = 'ops-reverse-<transactionId>';
SELECT status FROM transactions WHERE id = '<transactionId>';
```

Outside branch mode the reverse API refuses a booking that credited a payee (`target_account_id` is set).
A one-sided debit (no `target_account_id`) is reversed by returning the money to the payer and debiting the
bank's clearing account. A branch reversal debits the payee. If a two-sided booking still needs a correction,
stop and escalate to finance.

**Reconcile** means recording the decision with finance against the payment id, the key and the
transaction row from step 1: either "booked correctly (historical labels)", or "corrected by journal
<id>". This is a ticket, not a database write.

### Closing a corrected payment

After an out-of-band correction (reverse, adjustment, an accepted historical booking) the payment's
booking clock stays open, because only a strictly matched answer under its own key may close it and
generic status writes are refused. The alert keeps firing for that payment. Silence it in
Alertmanager with the ticket id, scoped to the alert name, and expire the silence when the payment no
longer heads the age query. There is no supported in-band "mark reconciled" operation yet. Do not
write `booking_proven_at` by hand.

A `REJECTED` domestic payment keeps its clock open too, because the gauge reads every status, and the
domestic rail has no counterpart of the SWIFT waiver (S3). While the alert is silenced, a later payment
with an unbooked debit does not page. So keep the silence short, and run the step 0 query daily while it lasts.
