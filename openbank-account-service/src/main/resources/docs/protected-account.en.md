# Protected account (chráněný účet, o.s.ř. §304c–§304e)

A debtor under enforcement may ask the bank for a **protected account**: a new, dedicated,
fee-free account that is outside general enforcement blocking. The bank opens it by contract
within **five working days from the request**, once the court's §304d(3) notice has arrived.
The bank never designates an existing account.

## Lifecycle

```mermaid
stateDiagram-v2
    [*] --> AWAITING_COURT_NOTICE: "request without notice"
    [*] --> READY: "request with notice"
    AWAITING_COURT_NOTICE --> READY: "court notice recorded (intake / counsel)"
    READY --> PENDING_APPROVAL: "officer proposes opening"
    PENDING_APPROVAL --> READY: "approver rejects (reason)"
    PENDING_APPROVAL --> OPENING: "different approver approves"
    OPENING --> ESTABLISHED: "new account opened and recorded"
    AWAITING_COURT_NOTICE --> WITHDRAWN: "withdrawal confirmed by a second identity"
    READY --> WITHDRAWN: "withdrawal confirmed by a second identity"
    PENDING_APPROVAL --> WITHDRAWN: "withdrawal confirmed by a second identity"
```

Three different people act on every request: legal intake or counsel records the court notice,
a legal officer proposes the opening, and a legal approver approves or rejects it. Withdrawal
needs the debtor's signed document and is confirmed by a second identity.

## Front-line servicing

`ROLE_OPERATOR` and `ROLE_SUPERVISOR` may read a request, file one for the debtor, and record
the debtor's withdrawal. These are explicit `account.protected.read`, `.request`, and `.withdraw`
grants; the protected read remains excluded from the generic operator/admin read rule. Front-line
staff cannot record the court notice, propose or decide an opening, or decide a withdrawal.
Those evidence and decision duties remain with the legal roles, and every protected-account
action remains denied to machine principals. A filing from front-line staff must not embed a
court notice; submit the notice separately through legal intake or counsel.

## Deadlines

| Date | Meaning |
|---|---|
| `dueBy` | Request date + 5 Czech working days (§304c(1)). Never moves. |
| `operationalDueBy` | Equal to `dueBy`, or the next working day after a late court notice. |
| `courtsNotifyBy` | Discovery of a second protected account + 7 days (§304c(1)). |

`ProtectedAccountDeadlineSweep` escalates once any unfinished request past its date
(`COURT_NOTICE_MISSING` or `ESTABLISHMENT_OVERDUE`).

## Configuration

| Key | Default | Notes |
|---|---|---|
| `openbank.protected-account.product-id` | none | Fee-free product the account is opened under. Unset: approval fails closed. |
| `openbank.protected-account.require-verified-notice` | `true` | `false` only in `%dev`. Never in a deployed environment. |
| `quarkus.rest-client.legal-process-service.url` | `http://localhost:8191` | Set `LEGAL_PROCESS_SERVICE_URL` to the deployed evidence-query service; unavailable means UNVERIFIED. |

## Runbook

- **`account-protected-account-deadline` liveness is stale.** The heartbeat is recorded only
  when every overdue request in a run was processed. A stale gauge with the scheduler running
  usually means ONE request fails on every run (a poisoned row), not that the sweep is dead.
  Check `openbank.protected_account.escalation.failures` and the log line
  `protected-account deadline escalation failed for request <id>`; fix or escalate that row by
  hand. The other requests are still being escalated.
- **Approval or OPENING resume answers 409 `COURT_NOTICE_UNVERIFIED`.** The court notice was not
  matched to one signature-verified inbound data-box message with the same court reference and a
  legal-intake attestation naming this debtor, its evidence version changed after approval, or
  legal-process was unavailable. Confirm the receipt extraction and attestation in legal-process and
  check `LEGAL_PROCESS_SERVICE_URL`; do not switch `require-verified-notice` off in production.
  A transient outage is recoverable: restore legal-process and repeat the approval/resume. Approval
  stores the verified evidence version; every OPENING resume requires VERIFIED with that exact
  version before account creation and before completion. A changed or missing version never resumes.
- **Approval answers 422 and the request stays `OPENING`.** The opened account did not belong to
  the debtor or product, or the debtor did not match the party directory. Nothing was recorded;
  investigate before the approver retries.
- **Court notifications** are not sent by this service; act on `ProtectedAccountEstablished` and
  `ProtectedAccountDuplicateDetected` until the outbound consumer exists.
