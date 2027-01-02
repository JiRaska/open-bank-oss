# API

The REST contract is formalized in [`openapi.yaml`](../openapi.yaml) (OpenAPI 3.1.0, `info.version 1.48.0`). Swagger UI is served at `/api/docs`. All paths are versioned under `/api/v1` (ADR-0048: the OpenAPI `major` == `openbank.api.version` == URL `/api/v{N}`).

Base path: `/api/v1/lending`. All endpoints require a Keycloak bearer JWT (`bearerAuth`).

In production, `/api/*` uses the bearer authentication mechanism on both the plain HTTP and
the 8443 mTLS listeners. The 8443 listener still requires a trusted client certificate for the
TLS handshake, but that certificate alone does not log a caller in to the API: a request with a
certificate and no bearer receives 401. A valid bearer supplies the API identity. Route role
checks remain mandatory; an OPA deny decision blocks a request only when `AUTHZ_ENFORCE=true`
(`authz.enforce` defaults to `false`). This keeps transport authentication separate from API
identity without changing the existing authorization settings.

## Authorization

The resource class is role-gated; the **acting principal is always the authenticated JWT subject** (`SecurityIdentity.principal.name`), never a client-supplied field. Class-level roles: `ROLE_LENDING_OFFICER`, `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN`. Per-endpoint overrides tighten this:

| Endpoint | Method | Roles | Notes |
|---|---|---|---|
| `/applications` | `POST` | (class roles) | Submit application (maker). 201 / 400 |
| `/applications` | `GET` | (class roles) | List applications by `partyId` (required query) |
| `/applications/{id}` | `GET` | (class roles) | 200 / 404 |
| `/applications/{id}/officer-dossier` | `GET` | (class roles) + `lending.read` on the requested id | Immutable evidence for drafting; no credit decision, model output or state transition. 200 / 401 / 403 / 404 |
| `/applications/{id}/advance` | `POST` | (class roles) | Advance one origination step; cannot leave `FOUR_EYES` or advance a post-decision application with no recorded decider. 200 / 409 / 422 |
| `/applications/{id}/decision` | `POST` | `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Decide at `FOUR_EYES` (checker). Checker must differ from maker. 200 / 409 |
| `/applications/{id}/disburse` | `POST` | `ROLE_LENDING_OFFICER`, `ROLE_ADMIN` | Disburse at `READY_TO_DISBURSE` with a recorded decision. Disburser must differ from maker and checker. 201 / 409 |
| `/loans` | `GET` | (class roles) | List loans by `partyId` (required query). Each row has `outstandingPrincipal`, the principal still owed; null means lending cannot state it (written off, or no schedule), never zero |
| `/parties/{partyId}/arrears` | `GET` | `ROLE_API` | Whether any open loan of the party is past due on the bank accounting day. Body is `{"overdue": boolean}`. Closed, settled, unwound, withdrawn and written-off loans are not counted. Engagement clears `ARREARS` only when this read succeeds and `overdue` is false. |
| `/parties/{partyId}/open-credit` | `GET` | service account of party-service | Whether the party has a loan, an application or a review of a declined application that is not finished. Body is `{"open": boolean}`. Closed and unwound loans are finished; a written-off loan is not. Party-service refuses a GDPR erasure when the answer is `true` or missing. |
| `/loan-book` | `GET` | `ROLE_API`, `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Loans on the book on `asOf` (optional, today in UTC by default) with rate terms and remaining installments. `ifrs9Stage` is the latest recorded stage, whatever its date. `assessmentAtAsOf` is the stage and days past due recorded by the provisioning cycle of `asOf` itself, null when that cycle did not cover the loan; AnaCredit reads it at month end (#9890). The whole book or an error, never a part. 200 / 400 / 403 |
| `/reporting/exposure-quality` | `GET` | service account of finrep-service, `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Recorded stage, days past due, forbearance and credit loss of the book on `asOf` (required), summed. No loan or party identifiers. Loans without an assessment for that day are only counted. 200 / 400 / 403 |
| `/reporting/allowance-movements` | `GET` | service account of finrep-service, `ROLE_CREDIT_RISK`, `ROLE_ADMIN` | Recorded movements of the loss allowance by stage from `from` to `to` (both required, inclusive) and transfers between stages, summed. No loan or party identifiers. What the records cannot tell apart is only counted. 200 / 400 / 403 |
| `/loans/{id}` | `GET` | (class roles) | 200 / 404 |
| `/loans/{id}/schedule` | `GET` | (class roles) | Repayment schedule |
| `/loans/{id}/installments/{installmentId}/repay` | `POST` | (class roles) | Repay all that is left of one installment, due or not. 200 / 409 |
| `/loans/{id}/repayments` | `POST` | (class roles) | Repay an amount of what is due (see below). Requires `Idempotency-Key`. 201 / 400 / 404 / 409 / 503 |
| `/loans/{id}/writeoff` | `POST` | `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN` | Write off remaining exposure. 200 / 409 |
| `/loans/{id}/collateral` | `POST` | (class roles) | Register collateral. 201 / 400 |
| `/loans/{id}/collateral` | `GET` | (class roles) | List collateral |
| `/loans/{id}/provisioning` | `GET` | `ROLE_CREDIT_RISK`, `ROLE_COMPLIANCE`, `ROLE_ADMIN` | IFRS 9 staging + ECL. Optional `asOf` (date). 200 / 404 |

The scheduled monthly IFRS 9 provisioning cycle (ADR-0028 Phase 3, `ProvisioningCycleScheduler`) is **not** REST-triggered in this increment — it runs only on `lending.provisioning.cycle.every`. `GET /loans/{id}/provisioning` remains the on-demand, non-persisted read; the persisted per-period history it does not yet expose lives in `loan_provisioning` (no read endpoint over it yet — a natural small follow-up).

## Four-eyes / segregation of duties

Origination is a maker-checker-disburser chain enforced server-side (ADR-0028 D5, EBA/GL/2020/06):

```
maker (POST /applications)           → application SUBMITTED, proposed_by = JWT subject
advance                              → FOUR_EYES, then stops until an explicit decision
checker (POST .../decision)          → OFFERED or DECLINED, decided_by = JWT subject
                                        409 if decided_by == proposed_by
advance after decision               → READY_TO_DISBURSE only with a recorded decider
disburser (POST .../disburse)        → DISBURSED + loan booked
                                        409 if disburser == proposed_by or decided_by
```

A decision is accepted only at `FOUR_EYES`; disbursement only at `READY_TO_DISBURSE`.
Generic `advance` at `FOUR_EYES` returns `409 FOUR_EYES_DECISION_REQUIRED`, and an application
past that point with no recorded decider returns `409 FOUR_EYES_DECISION_MISSING` on advance or
disbursement. These refusals leave the state unchanged and write a separate
`credit.application.transition.refused` outbox event, so a lifecycle reader does not mistake a
refused command for a transition.

## Request schemas (selected)

- **LoanApplicationRequest** — `partyId` (uuid), `requestedAmount` (Money), `nominalAnnualRate` (number), `termPeriods` (int), `periodsPerYear` (int, default 12), `method` (`ANNUITY`|`EQUAL_PRINCIPAL`|`BULLET`, default ANNUITY), `firstDueDate` (date). **No `proposedBy`** — the maker is the JWT subject.
- **DecisionRequest** — `approve` (bool, required), `reason` (string, nullable). **No `decidedBy`** — the checker is the JWT subject.
- **CollateralRequest** — `type` (string), `description` (nullable), `marketValue` (Money), `haircut` (number, default 0, validated to `[0,1]`).
- **WriteOffRequest** — `reason` (string, nullable). The acting principal is the JWT subject.
- **Money in requests** — the published schema remains `{ amount: number, currency: ISO-4217 }`. The reader also retains compatibility with decimal text and the legacy nested currency form.
- **Money in responses** — the existing wire form is `{ amount: number, currency: { code: "EUR", defaultFractionDigits: 2 }, isNonNegative: boolean, isZero: boolean, isNegative: boolean, isPositive: boolean }`. The OpenAPI `MoneyResponse` schema describes it separately so generated clients do not read the request's string currency shape as a response guarantee.
- **Repayment schedule and repayment result** — `LoanInstallment` uses that same `MoneyResponse` form for opening balance, principal, interest, payment and closing balance.
- **Compensation after a repayment** — principal repaid after a settlement quote lowers the compensation that settlement books, in proportion and rounded down to the cent. The stored quote keeps its figures, and settlement never books more than was quoted. The fee really charged is the ledger entry `settle-<quote id>-compensation`; there is none when it drops to zero.
- **Other monetary responses** — settlement quotes expose five `MoneyResponse` fields; collateral returns `marketValue` in that form. Loan lifecycle transitions return `Loan` with a `MoneyResponse` principal, and application advancement/decision returns `LoanApplicationResponse` with its requested amount.

Validation (application service): requested amount must be positive, term ≥ 1 period, nominal rate ≥ 0, proposer identity non-blank, haircut within `[0,1]`.

## Idempotency

CORS allows an `Idempotency-Key` header, and the service has a Redis client configured for idempotency plumbing (via libs). At the **ledger boundary**, idempotency is intrinsic: each posting's economic-event reference (e.g. `loan:<id>:disbursement`, `loan:<id>:inst:<n>:accrual`) is used as the ledger `idempotencyKey`, so replays collapse to a single journal. The accrual pass is idempotent via the `interest_accrued` row flag.

## Error model

Legacy errors return `application/json` with shape `{ "error": "<message>" }`.
The coded four-eyes refusals return `{ "error": "<code>", "message": "<description>" }`;
their bodies contain no proposer, checker or disburser identity. Status mapping in `LendingResource`:

- `400 Bad Request` — validation failures on create (`applyForLoan`, `registerCollateral`).
- `404 Not Found` — unknown application / loan (and on `provisioning` lookup failure).
- `409 Conflict` — illegal state transition or four-eyes / segregation-of-duties violation.
  Coded refusals use `FOUR_EYES_DECISION_REQUIRED`, `FOUR_EYES_DECISION_MISSING` or
  `SEGREGATION_OF_DUTIES` (advance, decision, disburse).
- `201 Created` — application accepted, loan disbursed, collateral registered.
- `200 OK` — reads, decision applied, repayment recorded, write-off, provisioning snapshot.

## Versioning

`/api/v1/...` URL path; `X-API-Version` / `X-Service-Version` headers and `/api/v1/info` are served by `openbank-libs`. The OpenAPI contract version (`info.version`) is the API-contract axis (ADR-0048), independent of the release `version.txt`.

## Human review of an engine decline

A customer whose application the decision engine declined can request human review, and a person decides it. Not supported yet: expressing a view, contesting the decline with a statement, and receiving a reason for the outcome. A declined application stays `DECLINED` (terminal, ADR-0211 D1); the review is its own record.

| Endpoint | Method | Caller | Notes |
|---|---|---|---|
| `/intake/applications/{id}/decline-review` | `POST` | customer-edge principal only (`lending.intake`) | The applicant (from `X-Customer-Party-Id`) asks; `Idempotency-Key` required. 201 first request, 200 repeat (same review), 404 not the caller's application, 409 `NOT_ENGINE_DECLINE` / `REVIEW_WINDOW_ELAPSED` |
| `/decline-reviews` | `GET` | `ROLE_CREDIT_RISK`, `ROLE_ADMIN` (humans) | Pending reviews, oldest first, each with the engine's recorded reason codes and policy versions |
| `/decline-reviews/{id}/decision` | `POST` | `ROLE_CREDIT_RISK`, `ROLE_ADMIN` (humans) | `{outcome: CONFIRMED\|OVERTURNED, reason}`. Reason mandatory (10-512 chars). `Idempotency-Key` required (a retry answers 409 `REVIEW_ALREADY_DECIDED`). 409 `REVIEW_ALREADY_DECIDED` / `SELF_REVIEW` (principal name equals the party id only; no staff-to-party mapping exists) / `SUCCESSOR_NOT_ORIGINABLE` (an overturn intake would refuse today; the review stays open). The successor gets a recomputed first due date and today's compliance pack, but keeps the original rate and has no engine evaluation of its own |

- **Only an engine decline is reviewable**: `DECLINED` with a stored engine outcome `DECLINE` and no recorded human decider. A decline a person made or confirmed is never looped back.
- Replay records are scoped to the customer party. The same key for the same party replays the original response; a fresh key returns the existing review.
- **At most once per application** (unique in the schema); a repeat returns the existing review. The window is `lending.decline-review.window-days` (env `LENDING_DECLINE_REVIEW_WINDOW_DAYS`, **default 30**), counted from the engine's evaluation time.
- **The reviewer is not bound by the engine outcome** but sees it: the engine's reason codes and policy versions are snapshotted on the review when it is requested. The reviewer is recorded by the JWT principal name. The only conflict check is that this name must differ from the applicant's party id. Nothing links a member of staff to a party, so a reviewer who is also the applicant is not detected.
- **CONFIRMED** records the human decision; nothing else changes. **OVERTURNED** does not resurrect the declined application: it opens a *successor* application in `FOUR_EYES` (carried-forward facts, no engine evidence copied), linked both ways (`loan_decline_review.successor_application_id`, `loan_application.predecessor_application_id`) with the reviewer recorded as proposer. The credit decision is then made by the existing four-eyes decision, whose approver must differ from the proposer, so the reviewer cannot approve it.
- **Events** (outbox, `schemaVersion` 1, identifiers and machine codes only, never the reviewer's free text): `credit.decline_review.requested`, `credit.decline_review.confirmed`, `credit.decline_review.overturned`; an overturn also emits `credit.application.transition` for the successor.
- **What the customer sees**: the review status only. A repeat request with a new key returns the current status.
- **Before the app offers this**: the customer app must not offer the review until a customer can attach a statement that the reviewer sees.
- **Clients**: these endpoints serve customer-edge and staff tools. Whether a given environment exposes them to customers or reviewers depends on the customer-edge and admin-ui releases deployed there.

## Customer-edge caller identity

Customer intake, quote, credit journey and financial-health routes bind their configured customer-edge workload to the verified JWT client id (`azp`), subject and matching Keycloak service-account username. A username or role alone cannot authorize an M2M request; missing caller configuration fails closed.

`POST /api/v1/lending/intake/quotes` takes the customer party from `CustomerContext.scope` over the `X-Customer-Party-Id` header. A customer-acting caller that omits the header, or sends a value that is not a UUID, is refused with 400 and is not priced. The named customer-edge principal check is unchanged.

### Recorded signature receipt

The explicit `POST /api/v1/lending/applications/{id}/sign` command stores `signatureRecordedAt`
with the signature artefact hash, `SIGNED` state and `credit.application.transition` outbox row
in one PostgreSQL transaction. The event's `occurredAt` equals the stored receipt instant.
An existing loan's `applicationId` links the loan back to its application evidence. Earlier or
implicitly advanced applications can have an unknown receipt time. The field attests the time
Lending recorded the receipt and has no legal inception semantics for AnaCredit (#9890).

## Czech consumer credit policy revisions

`GET /api/v1/lending/risk/policy?asOf=YYYY-MM-DD` returns the applicable Czech consumer credit
policy as of the requested day in Europe/Prague. Versions 1 and 2 are the starter rules.
Credit-risk staff use the risk console or `POST /api/v1/lending/risk/policy/proposals` to submit a complete set with one
revision number and future effective date. Submit all four table kinds and retain the adverse
bureau exclusion and both affordability limits. The pinned compliance pack adds its statutory
checks during evaluation. The proposal validates each operand against the inputs that origination supplies.

A second staff member reviews the stored content and hash before posting an explicit decision to
`/api/v1/lending/risk/policy/proposals/{id}/decide`. Approval takes effect on the proposed day
and the database verifies that the day is still in the future when committing the decision.
Both POSTs require `Idempotency-Key`. Repeat the same key and request after an interrupted response.
The original response can be replayed by the same staff subject after approval, rejection or the
policy's effective date. The command receipt and revision commit in the same transaction. A
new proposal with identical pending or approved content returns `CREDIT_POLICY_DUPLICATE_CONTENT`.
Rejection preserves the original evidence and allows a fresh proposal with the same content.
The engine records the selected table versions with the application decision. Other jurisdictions
and products use their starter policies. Preserve the revisions and their command receipts during a service rollback.
Once an approved version is in effect, coordinate any rollback with Credit Risk because reverting
the reader would also revert the policy applied to new applications.

## Repayment of an amount (ADR-0264 phase D)

`POST /loans/{id}/repayments` takes `{"amount": Money}`. Due is the unpaid part of every installment
whose due date is not after the bank accounting day. The amount is split in the loan's allocation order,
copied from the catalog revision at origination: one component across all due installments, oldest first,
then the next. A component the order leaves out is never paid. A loan without a pinned order uses
`FEES, PENALTY, INTEREST, PRINCIPAL`. Lending charges no loan fees or penalties today, so nothing is ever
due for those two.

| Status | `error` | Meaning |
|---|---|---|
| 201 | | Complete. A replay of the same key returns the same receipt with `X-Idempotency-Replayed: true` |
| 409 | `REPAYMENT_EXCEEDS_DUE` | More than is due; nothing was taken. Use a settlement quote to repay early |
| 409 | `REPAYMENT_IN_PROGRESS` | Another repayment of the loan is not finished; retry that one first |
| 409 | `SETTLEMENT_IN_PROGRESS`, `WITHDRAWAL_IN_PROGRESS` | The settlement or withdrawal of the loan is not finished; finish it first |
| 409 | `LOAN_NOT_REPAYABLE` | The loan is closed, settled, withdrawn, unwound, written off or being voided |
| 409 | `NO_DEBIT_ACCOUNT`, `DEBIT_REFUSED` | The borrower was not debited. Final for the key; use a new one |
| 409 | `IDEMPOTENCY_KEY_REUSED` | The key belongs to a repayment of another amount |
| 503 | `REPAYMENT_INCOMPLETE` | Committed but not finished; money may have moved. Retry with the same key, or leave it to the recovery job |

`POST /loans/{id}/installments/{installmentId}/repay` answers an unfinished repayment with the same 503 body.
Once the recovery job has finished it, repeating that call answers 409, because the installment is paid.

Missing cover usually answers 503 first and not 409. The payment retries the hold for more than six seconds
before it gives up, and lending waits three. Repeat the request with the same key after about ten seconds:
it then answers 409 `DEBIT_REFUSED`. If nobody repeats it, the recovery job records the refusal.

## Retrying a settlement or withdrawal

`POST /loans/{id}/settle` and `POST /loans/{id}/withdrawal` decide their amounts once and commit them
before the first ledger posting. A 503 means they are committed and perhaps partly posted. Repeat the same
request, or leave it to the recovery job: it books exactly the committed amounts, even when the quote has
expired or the cooling-off window has closed since.

| Status | `error` | Meaning |
|---|---|---|
| 503 | `SETTLEMENT_INCOMPLETE`, `WITHDRAWAL_INCOMPLETE` | Committed but not finished; repeat the request |
| 409 | `SETTLEMENT_IN_PROGRESS`, `WITHDRAWAL_IN_PROGRESS` | Another termination step was asked for meanwhile; nothing changed |

Meanwhile both repayment endpoints, write-off and reschedule answer 409 as well. Every other refusal of a
termination step stays 422. Once the job has finished the settlement, repeating the request answers 422,
because the loan is already closed; read the loan to confirm it.
