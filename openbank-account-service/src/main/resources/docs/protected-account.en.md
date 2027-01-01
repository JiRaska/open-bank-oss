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
    OPENING --> READY: "approver rejects an opening whose approver has no recorded sub"
    OPENING --> ESTABLISHED: "new account opened and recorded"
    AWAITING_COURT_NOTICE --> WITHDRAWN: "withdrawal confirmed by a second identity"
    READY --> WITHDRAWN: "withdrawal confirmed by a second identity"
    PENDING_APPROVAL --> WITHDRAWN: "withdrawal confirmed by a second identity"
```

Three different people act on every request: legal intake or counsel records the court notice,
a legal officer proposes the opening, and a legal approver approves or rejects it. Withdrawal
needs the debtor's signed document and is confirmed by a second identity.

The request detail shows the approver who filed the request (`requestedBy`) and the account entered
as the one under enforcement (`enforcedAccountId`). `requestedBy` is null, meaning unknown, on a
request filed before migration V45. Whoever filed a request may also approve it, unless they
recorded the court notice or proposed the opening; the filer is shown, not compared.

## Front-line servicing

`ROLE_OPERATOR` and `ROLE_SUPERVISOR` may read a request, file one for the debtor, and record
the debtor's withdrawal. These are explicit `account.protected.read`, `.request`, and `.withdraw`
grants; the protected read remains excluded from the generic operator/admin read rule. Front-line
staff cannot record the court notice, propose or decide an opening, or decide a withdrawal.
Those evidence and decision duties remain with the legal roles. Machine principals are denied every
protected-account action, with one exception: customer-edge's own client may read a party's status
(see [API](03-api.en.md#protected-account-status-api-1390)). A filing from front-line staff must not embed a
court notice; submit the notice separately through legal intake or counsel.

## Deadlines

| Date | Meaning |
|---|---|
| `dueBy` | Request date + 5 Czech working days (§304c(1)). Never moves. |
| `operationalDueBy` | Equal to `dueBy`, or the next working day after a late court notice. |
| `courtsNotifyBy` | Discovery of a second protected account + 7 days (§304c(1)). |

`ProtectedAccountDeadlineSweep` escalates once any unfinished request past its date
(`COURT_NOTICE_MISSING` or `ESTABLISHMENT_OVERDUE`).

## Product (ADR-0405 D6)

Approval asks product-catalog `GET /api/v2/qualifying-offerings?capability=legal.protected-account&country=CZ`
and opens the account under the single offering whose PUBLISHED revision qualifies, pinned to that
revision and in its currency. No configuration names the product. Zero or several qualifying
offerings answer 409 `PROTECTED_ACCOUNT_PRODUCT_NOT_UNIQUE` and open nothing; an unreachable catalog
answers 503 `PRODUCT_CATALOG_UNAVAILABLE`. So does an offering that does not explicitly exclude an
overdraft. An approval interrupted after the account was opened resumes on that account and its
original pin without asking the catalog again. Until the CZ jurisdiction pack leaves `design` and a
checker publishes the seeded `CZ_PROTECTED_ACCOUNT` draft, approval stays refused with 409.

## How two people are told apart

Every step stores the username, which the API and events show, and the token `sub`, which stays the
same when an account is renamed and is never shown. Two steps are by the same person when **either**
matches: a renamed account is still recognised, and someone who received a former username is
refused as well. A token without a `sub` cannot change a request (403).

A step recorded before migration V50 has no `sub`. A decision that rests on it is refused with 403
`FOUR_EYES_SAME_IDENTITY` until the step is taken again:

| Stored without a `sub` | Way on |
|---|---|
| Proposal | An approver rejects it; an officer proposes again. |
| Court notice | In READY, intake or counsel records the same notice again; every fact must be equal. The verification is checked anew. |
| Withdrawal | An approver declines it; it is recorded again. |
| Designation | An approver rejects it; it is recorded again. |
| Re-designation call | In REQUESTED, an officer sends the same letter reference and date again; the deadline stays. In DESIGNATED, an approver rejects the designation first. |
| Approval of an interrupted opening | An approver rejects it. The request returns to READY; the notice is recorded again if its recorder has no `sub`, then a new proposal and approval follow. An account already opened for the request is kept: the new approval completes on it, and the request cannot be withdrawn. |
| Approval of a completed opening | Nothing to do: the account stays established. Only repeating the approval call answers 422. |

Whoever recorded the notice or issued the call first stays excluded, by username, from proposing,
approving, withdrawing or confirming.

The same applies to an officer whose username changed since the previous re-designation cycle: the
first call of the next cycle is stored without a `sub`. Send the same call once more before the
designation is recorded.

## Re-designation of the enforced account (§304c(4))

Once a protected account is ESTABLISHED, the bank may call on the debtor to designate a new
source (enforced) account at this bank.

```mermaid
stateDiagram-v2
    [*] --> REQUESTED: "officer records the bank's call (deadline frozen)"
    REQUESTED --> DESIGNATED: "intake / officer records the debtor's signed designation"
    DESIGNATED --> REQUESTED: "approver rejects (reason)"
    DESIGNATED --> COMPLETED: "different approver confirms; enforced account switches"
    COMPLETED --> REQUESTED: "a later call starts a new cycle"
```

- The designated account must be the debtor's own, open account here (foreign or unknown: 404),
  not the protected account itself and not the current source (400).
- The confirmer is never the identity that recorded the designation nor the one that issued
  the call (403 `FOUR_EYES_SAME_IDENTITY`).
- Confirm and reject include `expectedVersion` from the reviewed detail's
  `redesignation.reviewVersion`. If the request changed, the decision returns 409
  `CONCURRENT_MODIFICATION`. Reload the detail and review the current designation before deciding.
- `redesignation.dueBy` is computed by the shared legal-deadline evaluator and never moves; a
  rejection keeps it. `deadlineBasis` records where it came from. The sweep escalates an open
  cycle past `dueBy` once (`ProtectedAccountRedesignationEscalated`).
- `ProtectedAccountEnforcedAccountRedesignated` is the event a funds-routing consumer switches on.

## Work list

`GET /api/v1/protected-account-requests?status=&overdue=&page=&size=` (default size 50, max 200),
newest first, for legal, compliance, and audit roles. Front-line detail access remains by known
request ID and does not grant this work list. `overdue` = escalated, past the running establishment
deadline, or an open re-designation past its deadline.

## Configuration

| Key | Default | Notes |
|---|---|---|
| `openbank.protected-account.require-verified-notice` | `true` | `false` only in `%dev`. Never in a deployed environment. |
| `openbank.protected-account.redesignation.deadline-rule` | `calendar-days-after` | §304c(4) deadline rule for the shared evaluator; `working-days-after` binds CZ-STATUTORY. The CZ pack has no §304c(4) requirement yet, so provenance reads `source=config, verification=unverified`. An unsupported value stops boot. |
| `openbank.protected-account.redesignation.deadline-amount` | `14` | Period length. Pending legal confirmation (see #18098). |
| `quarkus.rest-client.legal-process-service.url` | `http://localhost:8191` | Set `LEGAL_PROCESS_SERVICE_URL` to the deployed evidence-query service; unavailable means UNVERIFIED. |

## Runbook

- **`account-protected-account-deadline` liveness is stale.** The heartbeat is recorded only
  when every overdue request in a run was processed. A stale gauge with the scheduler running
  usually means ONE request fails on every run (a poisoned row), not that the sweep is dead.
  Check `openbank.protected_account.escalation.failures` (tag `kind` = `establishment` or
  `re-designation`) and the log line `protected-account <kind> escalation failed for request <id>`;
  fix or escalate that row by hand. The other requests are still being escalated.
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
