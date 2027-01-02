<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — domestic-payment-service

- **Date:** 2026-06-17
- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). **Money-path** bounded context.
- **Service ADR:** see `docs/adr/`; platform controls per ADR-0029/0030/0034.

## 1. Scope & purpose

Domestic payment initiation and status: create payment, query, status. Initiates value transfer
to a beneficiary — a primary fraud target.

## 2. Data flow (DFD)

```
[Operator/Payments role, channels] --> (REST /api/v1/domestic-payments) --> [domestic-payment-service] --> [(Postgres: domestic_payments)]
                                                                                  |
                                                                                  +--> [(domestic_payment_outbox)] --> [Kafka payment events] --> clearing/ledger
                                                                                  |
[Kafka compacted delegated reservation state] --> [durable binding projection] --+
                                                                                  |
                                                                                  +--> [fraud-service] (shadow, OIDC CC / mTLS, fail-open)
                                                                                  |
                                                                                  +--> [clearing-simulator] (pacs.008 out / pacs.002 in; OIDC CC; ADR-0104 D4; flag-gated)
                                                                                  |
                                                                                  +--> [document-service] (GET .../templates, POST .../templates/preview; OIDC CC; ADR-0248 #3; synchronous, on customer request only)
```

- **External entities:** payment-initiating channels/operators, downstream clearing & ledger,
  clearing-simulator (Czech CERTIS proxy; swap-point for real CERTIS connector).
- **Trust boundaries:** caller↔service (mTLS+OIDC+OPA); service↔Postgres; service↔Kafka;
  service↔fraud-service (OIDC client-credentials + mTLS, internal cluster-only, shadow/read-only);
  service↔clearing-simulator (OIDC client-credentials; cluster-internal; pilot flag off by default).
- **Assets:** payment instructions, amounts, debtor/creditor accounts.

## 3. Authn/Authz

- `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")` on initiation; read includes `ROLE_VIEWER`.
- OPA enforce; SCA expected for customer-initiated payments.

## 4. STRIDE

| Threat | Vector | Mitigation |
|---|---|---|
| **S**poofing | Forged initiation | OIDC + role; mTLS for service callers |
| **S**poofing | Forged `pacs.002` ACSC from clearing-simulator (ADR-0104 D4) | clearing-simulator is cluster-internal only; OIDC CC verifies identity; `Pacs002Reader` validates XML schema before parsing; scheme accept moves payment to SENT_TO_CLEARING, then settlement call to transaction-service (ADR-0108) triggers the debit |
| **T**ampering | ACSC verdict triggers double-booking via settlement retry | Idempotency key `domestic-settlement-<paymentId>` on transaction-service; 409 = already-booked success; debit runs once regardless of Temporal retries |
| **T**ampering | Alter amount/beneficiary in flight | Server-validated instruction; signed/immutable once accepted; audit |
| **T**ampering / **I**nfo disclosure | Reuse another caller's `Idempotency-Key`, or change amount/beneficiary while receiving the first caller's cached 201 body | Redis is no longer an authority for create-payment responses. A canonical SHA-256 over the complete normalized command, issuer-qualified actor scope, synthetic classification and delegation/reservation binding is stored on `domestic_payments` in the same transaction as the payment and outbox. Exact digest replay returns the durable row; any mismatch and every legacy NULL fingerprint fail closed with 409 `IDEMPOTENCY_KEY_REUSED`. The DB unique key arbitrates concurrent creators; the losing transaction (including its outbox) rolls back before its winner is fingerprint-verified. Cutover is blue/green with creates quiesced and drained for the 15-second request timeout, never a mixed-writer rolling interval. |
| **T**ampering | A held business release uses a new rail key and repeats an earlier direct payment | Verified customer-edge attaches the authoritative original-key digest to the release header. A PostgreSQL unique index unifies that digest with the same digest of legacy rail keys. A conflict rolls back payment, outbox and any reservation change before returning a generic 409. Exact approval-ID replay compares the digest and full request fingerprint. The frozen rail payload and external event contain no new receipt metadata. |
| **T**ampering | An older rail ignores new release metadata and executes an approval without the original-key guard | Mode-bound Edge releases use a dedicated route with a mandatory digest and verified workload identity. Older provider versions lack this writer. The route shares the existing atomic payment and outbox transaction. |
| **T**ampering / **I**nfo disclosure | An ordinary payment uses an approval UUID as its rail key and is mistaken for a released approval | Named customer-edge supplies the rail key, debit account, customer scope and original submission digest. PostgreSQL matches all four. FOUND echoes the stored digest so an older provider's response without proof remains inconclusive. Ordinary direct lookup requires a null digest. |
| **T**ampering / **E**oP | Forged, replayed or reordered delegated reservation snapshot authorizes a payment | The default-OFF Kafka consumer accepts the exact version-1 envelope and complete immutable tuple only. A domain-separated SHA-256 binds the raw Idempotency-Key without retaining it. PostgreSQL stores the monotonic reservation revision; same/stale revisions are idempotent, contradictory tuples fail to DLQ, and cross-pod timestamps never override the version. Source timestamps are truncated to PostgreSQL's microsecond precision before both persistence and comparison, so a nanosecond-bearing first delivery/redelivery cannot become a false contradiction. The create transaction locks PENDING and revalidates grantee, grantor/debit owner, account, amount, currency, operation, delegation and key hash before atomically inserting payment+created outbox and moving to BOUND. |
| **T**ampering / **E**oP | A delegated request names the reserved account id but supplies another debtor account number/bank code, or the account has moved to another owner | Before any payment/outbox/workflow side effect, the default-OFF use-case rebuilds the canonical Czech IBAN from the normalized debtor coordinates, requires account-service to resolve it to the exact reserved resource id, and independently requires that id's owner to equal the reservation grantor. A different resolved id/owner is a permanent tuple mismatch; an unresolved result (404 and outage are deliberately treated alike here) is retryable `AccountAuthorityUnavailable`, never authorization. The repository still locks and revalidates the tuple in the create transaction. |
| **T**ampering / **R**epudiation | Create races an absence finalizer, or a future code path inserts a standalone payment against PENDING and later releases its reservation | Pessimistic row lock plus deferred two-way FKs serialize the race. The inverse link is composite `(reservation_id,payment_id)`, backed by a non-partial unique target, so PENDING+NULL cannot authorize any delegated payment and only the exact BOUND pair can commit; owner rows pass via `MATCH SIMPLE` NULL reservation. Exactly BOUND+payment+created outbox or permanent FINALIZED_ABSENT+absence outbox can commit; failures roll back the entire transaction. Tombstones are retained and delayed RESERVED cannot reopen them. No HTTP callback and no blind delegation TTL release exists. |
| **I**nfo disclosure | Indefinitely compacted state retains caller-controlled Idempotency-Key text | Only lowercase domain-separated SHA-256 is published and persisted (`openbank.delegation.spend-reservation.idempotency-key.v1`, NUL delimiter, raw UTF-8 key). The callback also carries only this digest. |
| **R**epudiation | Customer/operator denies initiating | AuditEvent + SCA evidence + correlation id |
| **I**nfo disclosure | Payment history harvesting | AuthZ scoping; `ROLE_VIEWER` read-only, owner-scoped |
| **I**nfo disclosure | Domain metrics leak PII / enable per-payment inference via high-cardinality labels | `DomainMetrics` low-cardinality contract (ADR-0077 / ADR-0079): the `openbank.outbox.backlog` gauge is tagged **only** by `service="domestic"` — never a payment id, IBAN, amount, debtor/creditor identity, or any PII. The value is a read-only `COUNT` of PENDING+FAILED outbox rows refreshed off the scrape thread (a cached `AtomicLong` ticked by a scheduled `suspend` query), so a Prometheus scrape touches neither the DB nor payment data. `/q/metrics` is cluster-internal |
| **D**oS | Initiation flooding | Rate limit; idempotency |
| **E**oP | Viewer initiates payment | Distinct `ROLE_PAYMENTS`; deny-by-default |

## 4a. Four-eyes approval (ADR-0155) — STRIDE supplement

`PATCH /status` (`domestic-payment.transitionStatus`) is a money-path action OPA (`rest.rego`)
flags `four_eyes_required`. New endpoint `PATCH /api/v1/domestic-payments/approvals/{id}` lets a
DIFFERENT operator decide the resulting `PendingApproval`; the maker retries `PATCH /status` with
an `X-Approval-Id` header. It is the only action of this service that the policy flags; payment
creation is not gated by this mechanism.

**State today.** `authz.four-eyes.enforce` is `false`: the code default, and the deployed manifest
sets `AUTHZ_ENFORCE=true` but no `AUTHZ_FOUR_EYES_ENFORCE` (a dated exception in `rules.yaml:
four_eyes_enforcement`). A flagged request is therefore counted and executed without a second
approver, and no approval record is created. Everything below describes what applies once
enforcement is switched on (see ADR-0155).

**Two stores, one selected when the image is built** (`openbank.approval.store`):

| | `redis` (default, every deployed image) | `postgres` (dormant pilot, #16917) |
|---|---|---|
| Record | Redis hash, shared libs-runtime store | Row in `domestic_operator_approvals` (V26, created with either store and empty under `redis`) |
| Expiry | 24 h pending; a decision starts a new 24 h | 24 h from creation, kept through the decision; checked on every read, decision and claim |
| Removal | Redis TTL | Scheduled purge one day after expiry: each replica deletes at most 500 rows a minute |
| Transitions | Lua scripts | Row lock (`PESSIMISTIC_WRITE`) in one transaction |
| Restart or failover | As durable as the Redis instance | As durable as the payments database |

Neither store is a permanent audit trail.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")` + OPA `@Authorize(action="domestic-payment.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own request (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer, and `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real person. With the `postgres` store a table CHECK also refuses any decided row whose `decided_by` equals `maker_id`, so a write that bypasses the store cannot record one |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different request | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` + request fingerprint to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) before the handler runs; any mismatch leaves the approval unconsumed and re-issues a fresh pending approval instead of proceeding. The fingerprint is a SHA-256 over the intercepted method and the canonical JSON of every business argument (`ApprovalRequestBindings`), here the payment id, target status, reject reason and reject detail, so an approval to cancel cannot be spent on another transition. An approval without a fingerprint never satisfies a request |
| **T**ampering | Two operators decide the same request at once, or the maker sends the approved request twice in parallel | Decision and claim are each one atomic transition: exactly one caller succeeds, the other gets 409 or, if it arrives after the claim, is paused again. In the `postgres` store the status check and the write happen under the row lock |
| **T**ampering / **A**vailability | The process dies after the approval is marked `EXECUTED` and before the status change commits: the approval is spent and nothing happened | Accepted window, see *Claim before effect* below |
| **R**epudiation | No record of who approved a gated transition | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself. Bounded in both stores and not a permanent audit trail (ADR-0155 Negative consequences): `redis` drops it by TTL, `postgres` deletes it one day after expiry, about two days after creation. The `domestic.payment.status-changed` event names neither the approval nor the checker, so once the record is gone the checker cannot be recovered from this service. The outbox row keeps the approval id in a column that is never published, until outbox retention deletes it |
| **I**nfo disclosure | Approval id enumeration reveals payment/action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a UUID, random in `RedisApprovalStore` and time-ordered in the `postgres` store. The latter is easier to narrow down, so the role gate and the OPA check on every call are the control, not the id |
| **I**nfo disclosure | The `postgres` store puts operator ids and the request summary at rest in the payments database, its replicas and backups | The summary is capped at 1024 characters and redacts credential-like fields only, so a free-text reject detail is stored as typed. Live rows go with the purge; copies in backups last as long as the backup |
| **I**nfo disclosure | (issue #5679) `GET /api/v1/domestic-payments/approvals` lists every pending four-eyes request with its `makerId` and age | Role-gated `ROLE_OPERATOR`/`ROLE_ADMIN`/`ROLE_PAYMENTS` + `@Authorize(action = "domestic-payment.approval.read")`; the payload carries approval metadata only — the action name, the resource id and who asked — never payment/account details, which stay behind the existing read-role gate (I1 above). Limit clamped to 200 — an unbounded query parameter over a Redis scan is a trivially reachable amplification. Deliberately NOT filtered to exclude the caller's own requests: hiding a maker's request from them would not stop them attempting it (the guard is in the store's `decide`, server-side) and would only make the queue lie about its own depth |
| **D**oS | Flooding `PATCH /status` to exhaust the store with pending approvals | One maker may hold 20 unexpired pending approvals per action (`openbank.approval.max-pending-per-maker-action`); further requests are refused. The `postgres` store counts under a per-maker advisory lock, so parallel requests cannot exceed it. The rate limit of the gated endpoint also applies, and each `PendingApproval` is bounded to 86400s so abandoned records expire |

**Claim before effect.** The interceptor commits `EXECUTED` in its own transaction, then the handler
writes the payment and its outbox row in a second one. The order is deliberate: the reverse could
execute a request twice, this one can only lose it. A crash in between, or a refusal by the handler
after the claim (unknown payment, transition not allowed), leaves a spent approval with no status
change. Both stores have this window.

- **Effect on the maker.** A retry with the spent id does not execute. It is paused again and returns a
  new pending approval, which a checker has to approve. That is the whole remedy; a spent approval
  must never be set back to `APPROVED`.
- **Detection, `postgres` only.** The read-only query
  `openbank-domestic-payment/src/main/resources/db/reconciliation/approval-claims-without-status-change.sql`
  lists claims older than five minutes that no status change names. The transaction that changes the
  status also writes the spent approval's id to `domestic_payment_outbox.consumed_approval_id`, so the
  match is exact: neither the maker's replacement nor a transition by the payment workflow hides a
  lost claim. The column is null for a change made without an approval and is not in the event.
  Since #19318 the query is not run by hand: `ApprovalClaimReconciliation` runs it every 5 minutes
  (cron `openbank.domestic.approval-reconciliation.cron`) in the postgres build variant and sets the
  gauge `openbank_domestic_approval_unreconciled_claims`. `DomesticApprovalClaimsUnreconciled`
  (`openbank-infra/gitops/components/payments/prometheus-rules-approvals.yaml`, warning) pages on a
  finding that persists two schedule intervals; the fleet `WorkflowLivenessStale` pages on a run that
  stopped or fails, and `DomesticApprovalReconciliationGaugeAbsent` pages when the heartbeat exists
  but the gauge does not. Operator follow-up: runbook 0032, "Domestic approval claims unreconciled".
- **Residual risk.** Detection is now automated, but it stays time-limited by evidence: the purge
  deletes a claim about two days after the approval was created, and the query's proof needs the
  status-change outbox row inside `openbank.outbox.retention.sent-days` (default 7), so a finding
  nobody acts on within those windows leaves no trace. The retention invariant (sent-days must exceed
  the schedule interval + the 5-minute recency window + the approval lifetime) is documented in the
  service's operations doc and is not CI-enforced. With `redis` there is still no query: the maker's
  failed or unanswered request is the only signal, and the whole control is compiled out of the
  default image until the postgres store becomes the default.

**DFD update:** adds `Operator (checker) → GET /api/v1/domestic-payments/approvals → approval store`
and `Operator (checker) → PATCH /api/v1/domestic-payments/approvals/{id} → approval store`
alongside the existing `PATCH /status` edge; the maker's retry reuses the existing DFD edge. The
approval store is Redis (`approval-v2:*`) or, in a `postgres` build, the `domestic_operator_approvals`
table of the existing payments database: no new network edge or credential.
**Risk class:** integrity (segregation of duties) + confidentiality (approval record scope).
**Rollback:** `authz.four-eyes.enforce=false` (default) — the endpoint and store exist but do
not change any existing request's outcome until explicitly flipped.

### Funds recheck on release (ADR-0374)

Domestic requests the debtor's Account pocket in the held payment's currency. The Account
response must identify the same debtor account and currency before its available amount is
usable. Missing or inconsistent standing fails closed. The existing named caller and resource
permissions still govern the balance read. Deploy the additive Account read before switching
the Domestic client to the currency-specific request.

## 5. Residual risks / assumptions

Outbox v2 acknowledges `domestic_payment_outbox` rows only when a dispatcher owns the current claim token. A stale worker may still deliver an event, so downstream deduplication by event ID remains required. The compatibility rollout pauses all v1 dispatchers before v2 claims begin. The existing SENT retention and synthetic origin rules continue to apply.

- **Idempotency-key required** — only an exact, actor-bound retry may replay the durable payment;
  changed or unverifiable legacy requests are rejected with 409.
- **Global-key collision remains fail-closed:** V1's existing `UNIQUE(idempotency_key)` is intentionally
  retained for mixed-version safety. A key already used in another actor scope can therefore deny
  that same key to a victim (409), but can never replay or disclose the first actor's response. Do
  not weaken the constraint while an old writer can still omit the fingerprint. Follow-up must be
  an expand/contract rollout: first deploy every writer with a separately persisted one-way actor-
  scope binding and prove no legacy writers remain; then add/validate the scoped uniqueness rule;
  only in a later migration may the global unique constraint be removed. Until then clients should
  generate high-entropy keys and treat a cross-scope collision as terminal, not retry it unchanged.
- **Delegated-spend rollout is intentionally inert:** the consumer and finalizer are separate,
  default-OFF switches; GitOps provisions ACL/DLQ only, while the group/offset activation ConfigMap
  is deliberately absent until a compatible image is pinned. Enable projection/backfill first,
  then the separately approved workload-only
  create endpoint, and finalization last. Until the consumer is caught up, create returns the future
  425 semantic and the caller must retry; a permanent absence returns the future 410 semantic.
- **Account authority proof is an activation gate:** do not expose or enable the workload endpoint
  unless both canonical-IBAN-to-account-id and account-id-to-owner checks are green. A lookup outage
  must stay retryable and must produce no payment, outbox event or workflow start; it must never be
  downgraded to a tuple mismatch or treated as proof of ownership.
- **Finalizer availability trade-off:** a disabled/stalled finalizer retains PENDING rows and reserved
  headroom rather than releasing funds without proof. This fail-closed strand is observable/retryable
  and is safer than a time-only release; the callback is a transactional domestic outbox event.
- **Admission chain, not delivered with step A (ADR-0374):** (1) the decision on a hold's case is a
  single analyst's in aml-service, where ADR-0374 D3 asks for four eyes; (2) a hold reserves no funds, so
  the release evaluates the controls again but not the balance, which is checked where it always was, at booking, where
  ADR-0374 D13 asks for standing and balance at release; a control that cannot answer at release
  keeps the payment HELD, which is never a refusal and never a pass; (5) nothing in this service releases the spend reservation of a
  delegated payment that the chain rejects or whose hold expires; (3) the
  chain's `AUTHORITY` step is unbound on this rail: authority is decided when the payment is submitted
  (the customer edge, and the rail's create path), not again by the chain (ADR-0375 D1/D3); (4) between a party's suspension and account-service consuming it the
  accounts still report `mayDebit`, because the rail reads account standing and not party standing.
  Each is a precondition of switching the chain on in production, not of merging it off. A hold that
  outlives its expiry (a lost workflow run) is alerted on: `DomesticPaymentHeldPastExpiry`.
- **No tipping-off on the customer edge, whatever the admission switch says.** A reject reason that
  names a control (`SANCTIONS_HIT`, `FRAUD_SUSPECTED`, `AML_HOLD`, `DEBTOR_ACCOUNT_BLOCKED`) reads as
  the neutral `DECLINED` to the customer edge, with its detail withheld; staff and service callers see
  the real reason. Strictly narrowing against main, where the first two were readable, and deliberate:
  telling a customer a payment was stopped for a sanctions hit or a fraud suspicion is tipping-off.
  The reason is never null, so a client does not render an empty one.
- **A malformed review answer is not reviewable.** A control that asks for a human but names no
  evidence (a sanctions review with no matched entry) is answered as UNAVAILABLE in one place
  (`DomesticAdmissionChain.wellFormed`): no case decision could ever cover it, and holding it for
  review would request review after review until the hold expires.
- **Switching fraud enforcement off during a hold releases a fraud-held payment without a decision
  on its fraud evidence.** That is operator-controlled by configuration and is not changed here; it
  is made auditable: such a release is counted as `RELEASED_CONTROL_NOT_APPLICABLE` on the hold-end
  metric and logged at WARN with the lapsed control.
- **Ending a hold re-checks the hold under the row lock.** A release or reject of a HELD payment is
  written only if the review number and decision on the row are still the ones it evaluated, so a
  conclusion computed on an earlier review cannot land after the next review was requested.
- **Rollback of the image after switch-on** is allowed only with admission off and
  `openbank_domestic_payments_non_terminal{status="HELD"}` at 0: the previous image has no HELD status
  and does not poll the admission queue.
- SCA (sca-service) must gate customer-initiated transfers.
- **Four-eyes `PendingApproval` records are bounded, not a permanent audit trail** (ADR-0155):
  by TTL in Redis, by a purge one day after expiry in the `postgres` store. A requirement for
  "who approved what, forever" needs an additional store; none is implemented.
- **A four-eyes approval can be spent without effect** by a crash between claim and status change
  (§4a, *Claim before effect*). Accepted while the `postgres` store is a dormant pilot: it fails safe
  and the remedy is a new approval. A scheduled check with an alert is a precondition for making that
  store the default, because the evidence is purged after about two days.
- **Restart and failover of the `postgres` approval store are not proven in CI.** The harness
  `approval_restart_e2e.py` is run by hand; CI covers the store's transitions on real PostgreSQL only.

## 6. Change log

- **2026-12-24** — **psd2-service initiates payments for third parties (#15016).** `service-account-openbank-psd2` may create payments and read its own.
  - Ingress admits namespace `psd2`, where psd2-service runs. The policy above still decides what it may do. psd2-service's payment initiation is off by default.
  - `GET /api/v1/domestic-payments/third-party/{initiationId}` tells psd2-service alone whether an initiation already became a payment, and its id. It reveals no payment made under any other key.
  - **E**oP: unlike pension it is not tied to one debtor account, so the authority to debit is established by psd2-service and its client credential is protected accordingly. This rail contributes sanctions screening, the fraud gate, the check that the stated account matches the debtor IBAN, and the debtor standing check right before submission, which sends nothing without a yes and ends the payment as `REJECTED`. **It applies no customer payment limit.**
  - **Obligations of the caller**, met by psd2-service before it calls: the PSU owns the debtor account; the account's standing permits a debit, as an early refusal before the PSU approves; only the owner, an individual, pays, so accounts that need several signatures and delegates are refused; the debtor name comes from the party record; a single-use SCA is bound to amount, currency and payee (a consent is optional); the consent if any, challenge and TPP id are in its audit trail; the payment's TPP is checked before every read; `updatedAt` and `aggregateRevision` are not passed on; an `UNKNOWN` initiation is repeated with the same key or awaited, never reported as refused, because a running submission can still commit.
  - **Open:** Customer payment limits are not applied to third-party payments yet, neither here nor in psd2-service. Applying them is a precondition for enabling psd2-service's client.
  - **S**poofing: keys `psd2-payment:<uuid>` are reserved to it, so no caller can plant a payment in its namespace. The policy now matches scoped initiators by verified client instead of by principal name.
  - **E**oP: an operator role on the verified third-party client does not grant staff access. The service
    checks the client before listing payments, producing a confirmation, changing status or accessing
    the approval queue. The mixed-role HTTP tests also check that the payment and approval remain pending.
  - **I**nfo disclosure: reads and retries require the immutable PSD2 origin recorded on insert as well as a matching key.
    Historical rows default to false without a backfill. They return 404 by payment id, UNKNOWN by initiation
    and a conflict on replay. It gets the customer view, so a compliance hold is not disclosed to a third party. `ROLE_API` on the read route admits no other machine.

- **2026-12-31** — **Completeness of the sanctions answer (#15724).** The sanctions client reads
  `truncated`. With `truncated: true` the payment is held in every screened transfer scope, unless
  the answer blocks it. In the admission chain the sanctions step is then unavailable, so no case
  covers it. No new call, credential, stored data or event field.
- **2026-12-18** — **PostgreSQL four-eyes approval store, dormant (#16917, #19204).** Adds the
  `domestic_operator_approvals` table (V26) and a store selected when the image is built with
  `openbank.approval.store=postgres`; the default stays `redis` and enforcement stays off, so no
  deployed behavior changes. §4a now covers both stores: expiry, retention, request binding,
  self-approval refused in code and by a table CHECK, and the accepted window between claim and
  effect with its reconciliation query. The outbox gains a nullable, unpublished column naming the
  approval a status change spent. New data at rest: operator ids and request summaries, for
  about two days. Rollback: build with `redis` after draining approvals; keep the table.
- **2026-12-03** — **Agent-origin reference on payments (ADR-0400 D7).** `initiationOrigin`
  (channel `MCP_PROPOSAL`, proposal id, MCP client id, mandate id + revision) is accepted on create
  only from the verified customer-edge workload (anyone else: 403, nothing written), stored in five
  V24 columns guarded by a CHECK and an immutability trigger, part of the idempotency fingerprint
  (same key + different origin = 409), and published on the created and status-changed events in
  the same outbox transaction. *Repudiation:* disputes and fraud can tell an assistant-originated
  payment from the customer's own without asking delegation-service. *Information disclosure:*
  identifiers only; no payee, amount or reference is duplicated, and nothing about the assistant
  beyond its client id leaves delegation-service.

- **2026-11-13** — **Payment admission chain on the domestic rail (ADR-0374 delivery step A, default
  off).** With `openbank.domestic.admission.enabled` the workflow asks `PaymentAdmissionActivitiesImpl`
  before anything else; `DomesticAdmissionChain` binds account standing, the ADR-0032 sanctions screen and
  the ADR-0084 fraud score to the shared chain kernel, which fixes their order and maps a control that
  cannot answer to a hold. Whether a run goes through admission is one fact, the task queue it is
  started on (`AdmissionRun`, `DomesticPaymentRuns`). A run on the rail's own queue writes nothing a
  run of the previous implementation does not write (compared event for event with a history that
  implementation recorded). Only a build that knows the chain polls the admission queue, so a worker
  from before it is never handed a task of an admission run and cannot take one down the pre-chain
  path; with no such worker up, admission runs wait.
  - **New outbound read (trust boundary):** `GET /api/v1/accounts/{id}` on account-service is now read
    for `standing.mayDebit`, under the M2M identity the rail already uses for that route. **Tampering /
    spoofing:** the answer decides whether a payment is rejected, so the rail treats every unusable answer
    as *unavailable*, never as "may debit": an unknown account, a response without `standing`, a non-2xx
    and a timeout all hold the payment (`AccountServiceClient.debtorStanding`, `toStandingLookup`).
    A consumer pact pins the field and account-service replays it on a pull request.
  - **Elevation of privilege, release path:** a HELD payment is released only by the decision of its
    own case. `FraudHoldResolutionConsumer` accepts a decision only for the key
    `PaymentHoldPolicy.caseKey` (`payment-hold:domestic:<paymentId>`), so a case somebody else created
    for the payment and the fraud hold's case decide nothing. The decision is then written to the
    payment's row in one guarded statement (`recordHoldDecision`): only for a payment that is HELD
    with its case requested, once, and only before the hold's expiry. The workflow signal carries no
    decision at all; a forged, duplicated or lost signal changes no outcome. The key is derivable
    from the payment id, so it binds a decision to the right case and is not a secret; what stops a
    forged case is aml-service's provenance rule for that key namespace (see its threat model).
    Whoever may decide that case in aml-service can release the payment; that decision is a single
    analyst's today (see residual risks).
  - **Tampering, a release that skips a control:** an outage of sanctions screening longer than the
    re-evaluation window turns every payment submitted in it into a case, and none of them was
    screened. Releasing one on the case decision alone would send an unscreened payment.
    `PaymentAdmissionActivitiesImpl.release` is the one place a HELD payment becomes VALIDATED, and
    it evaluates the whole chain again: every bound control must answer and none may refuse. A
    refusal rejects; a control that still cannot answer leaves the payment HELD.
  - **Elevation of privilege, a clearance applied to something nobody reviewed:** a case opened
    for an outage, or for a fraud review, says nothing about a sanctions match that the control
    reports only at release, and a clearance of a match against one list entry says nothing about
    a match against another. A case decision covers exactly the evidence the case was shown. It is
    recorded on the row with the case request (`hold_case_reasons`: step, reason and a fingerprint
    of that control's evidence, canonical and order-insensitive), and `release` validates only if
    every "review" in the fresh evaluation is among them. A review whose evidence does not say what
    was found (a potential match with no matched entry) is never covered: such a payment is never
    released by a case and ends by its expiry. The fingerprint covers status and score per role and
    every matched list entry with its list, entry id, name and score. Residual: the screening
    contract returns no list version, so a change to other data of an entry is not told apart. Anything else keeps the payment HELD and requests a further review as
    a case of its own (`hold_review`, key `payment-hold:domestic:<paymentId>:<n>`). **Trust
    boundary, aml decision to rail:** the case key arrives from another service and is never parsed
    to authorise. The rail computes the one canonical key of the review number on the row and
    accepts a decision only on exact string equality, so no second spelling of a key (`:+2`, `:02`),
    no other payment's key and no earlier review's key decides anything, and the expiry still runs from the first
    `held_at`. The customer view does not change while this happens.
  - **Elevation of privilege, a hold released after its term:** a hold ends in rejection 48 hours
    after `held_at`. Expiry is checked first and from the row (`concludeHold`), and a decision is
    not accepted after it, so a late decision, or one accepted while no run was alive to apply it,
    cannot release the payment (ADR-0374 D3).
  - **Elevation of privilege, status endpoint:** `PATCH /{id}/status` answers 409 for a HELD payment
    always, and with the chain on for a RECEIVED payment while a re-drive attempt is left or a workflow
    run is open (ADR-0374 D13). It starts no workflow, so it could otherwise move a payment past
    controls that never ran. **Denial of service on one payment:** a RECEIVED payment with its
    re-drive spent and no open run is picked up by nothing, so there the endpoint allows REJECTED or
    CANCELLED and still refuses VALIDATED: an operator can refuse a payment admission never finished
    with and cannot wave it through. When Temporal cannot say whether a run is open the endpoint
    refuses. The state is counted (`openbank_domestic_payments_redrive_exhausted`) and alerted on.
    With the chain off this holds for a payment created for admission; any other keeps the exits its
    status allows.
  - **Denial of service, a hold without a run:** the hold lives on the payment's row (`held_at`,
    `hold_case_requested_at`, `hold_decision`) and the run keeps no state of it, so a run that dies
    loses nothing. Admission activities retry without limit and are re-entrant on the row, the
    re-drive sweep gives a HELD payment without an open run a new one, and a recovered run does not
    evaluate a payment whose case was requested, so a control answering differently later cannot
    release what a reviewer holds. `DomesticPaymentHeldPastExpiry` measures the hold's age from
    `held_at` and fires if all of that failed, or if no worker that knows the chain is running.
  - **Tampering with another service's state:** the chain evaluates a payment several times, and
    fraud-service stores and counts every score. The rail keeps the first real score on the payment
    and reuses it, so one payment adds one score to what fraud-service holds against the account.
  - **Repudiation / lost hold:** the move to HELD, its status event and the `PAYMENT_HELD` case request
    are one transaction (`PaymentAdmissionWrites.transition`), so a hold that needs a human cannot exist
    without its case request, and no case endpoint is called for a hold.
  - **Information disclosure:** `PAYMENT_HELD` travels on `openbank.domestic.payment.events`, which
    audit, context and pension also read. It carries the debtor's party id and account reference (both
    already on that topic) and, as evidence, statuses, scores and the matched list entry; never the
    debtor or creditor name. The customer is told nothing: no rejection this chain makes sends a
    notification, `customerSafeReason` renders `DEBTOR_ACCOUNT_BLOCKED` without naming a control
    (a freeze can be an AML block on the party), and the customer edge reads a HELD payment as
    RECEIVED on every read of the payment resource and on the submission lookup
    (`DomesticPaymentStatus.customerFacing`). The same reads withhold the reject reason and detail
    when the reason names a control: `AML_HOLD`, `SANCTIONS_HIT`, `FRAUD_SUSPECTED` and
    `DEBTOR_ACCOUNT_BLOCKED` reach the edge as a rejection with no reason
    (`DomesticRejectReason.customerFacing`). Before this the edge passed `rejectReason` through, so a
    customer could read `SANCTIONS_HIT` or `FRAUD_SUSPECTED` on their own payment; that predates the
    chain and is closed by the same mapping. Operators read the real status, reason and detail.
    Residual: the status-changed event on the rail's topic still carries the real reason to its
    service consumers.
  - **Denial of service:** an outage of account-service, sanctions-service or (with fraud enforcement on)
    fraud-service now HOLDS every payment instead of leaving it RECEIVED. Each is re-evaluated every
    15 minutes, five times, and only then becomes a case, so a short outage heals with no human and a
    long one becomes review-queue load: 75 minutes of outage turns every payment submitted in it into one
    case. A hold nobody decides is rejected after 48 hours, never released. Watch
    `openbank_payment_admission_step_unavailable_total{step,cause}`.
  - **Rollback:** set the flag to `false`. Payments already HELD keep their hold path (the activity
    evaluates a HELD payment whatever the flag says); no schema changes with the flag.
- **2026-11-08** — **Fraud hold enforced in SANDBOX (#4403).** The sandbox deployment sets
  `OPENBANK_DOMESTIC_FRAUD_ENFORCEMENT_ENABLED` and `DOMESTIC_FRAUD_HOLD_RESOLUTION_CONSUMER_ENABLED`
  together; application defaults stay `false`. New availability exposure, not a new trust boundary: while
  fraud-service is unreachable every payment is held (synthetic verdict) and, absent an analyst decision,
  rejected after 48 h — fail closed, never a pass. Watch `openbank_fraud_scoring_degraded{service="domestic"}`
  and `FraudHoldScoringUnavailable`. New metric `openbank_domestic_fraud_hold_duration_seconds{outcome}`
  (workflow time from HOLD to decision or timeout) carries no payment data. Rollback: both flags `false`.
- **2026-11-06** — **Fraud holds get a release path (#4403, still default off).** New consumer
  `fraud-hold-resolution-in` reads `openbank.aml.events`; `aml.case.status_changed.v1` gains additive
  `transactionId` and `alertCode`. For a `FRAUD_REVIEW` case CLEARED signals RELEASE and BLOCKED signals
  REJECT; every other status, code or a missing transaction id does nothing, so the hold still times
  out into rejection. **STRIDE**: new elevation path, since whoever may write the AML case decision or
  produce to that topic can release a held payment. Writes to the topic are limited to aml-service by
  ACL; `PUT /api/v1/aml/cases/{id}/decision` needs ROLE_OPERATOR, ROLE_ADMIN or ROLE_COMPLIANCE and has
  no separate four-eyes check on a release, an accepted gap while the flag is sandbox only. **Who can
  create a case**: any caller of `POST /api/v1/aml/cases` (the same three roles, plus internal
  producers such as the onboarding consumer and every payment rail), and `alertCode` and
  `transactionId` are free text it chooses. So neither proves which case a decision belongs to.
  **Binding enforced**: `aml.case.status_changed.v1` also carries the case's `idempotencyKey`; the
  consumer acts only when it equals `aml-<paymentId>-FRAUD_REVIEW`, the key the rail opens its case
  with, and the workflow checks that key again. The workflow also accepts a decision only while it is
  actually holding: a signal before the hold, after it ended, already decided, or for another case is
  ignored and counted (`openbank_domestic_fraud_hold_signal_ignored{reason}`), so a RELEASE cannot be
  pre-armed. **Residual**: a case creator who learns a payment id before the hold opens could create
  a case under that exact key first; the rail's own create then fails on the key and is swallowed, so
  that case is the one an analyst decides. Bounded by the decision itself needing the decision roles,
  and the payment id being server-generated. Tampering is bounded because a signal can only choose
  between the two outcomes of a waiting run, first answer wins, and sanctions screening has already
  passed. Routing (#15198 review fix): every run of a payment, including a screening re-drive, carries the
  one workflow id `domestic-payment-<paymentId>` (explicit ALLOW_DUPLICATE reuse, FAIL on conflict), and
  the decision is signalled to that id with no run id, so it reaches the current run and never a stale
  one. The re-drive previously used a suffixed id, so an analyst CLEAR on a re-driven hold missed it and
  the hold timed out into a false REJECT; it also started a parallel second run while the first was
  still holding, which Temporal now refuses. `delivery="NOT_WAITING"` remains only for a decision
  arriving after the hold ended; it is returned, counted and logged at WARN, and no hold is left
  pending behind it.

- **2026-10-30** — **Fraud enforcement restored as a workflow decision, default off (#4403, ADR-0084 §4.2).**
  New runs of `DomesticPaymentWorkflow` (behind the `fraud-enforcement` `Workflow.getVersion` marker;
  runs started earlier replay the shadow-only step) call a `fraudGate` activity that returns
  `PROCEED|HOLD|REJECT`. The flag `openbank.domestic.fraud.enforcement-enabled` is read by that
  activity and defaults to `false`; while false every payment proceeds exactly as before and the
  would-be decision is only counted (`openbank_fraud_enforcement_decisions_total{decision,mode="shadow"}`).
  With it on: a real ALLOW proceeds; DECLINE rejects with `FRAUD_SUSPECTED` (not `SANCTIONS_HIT`);
  CHALLENGE, REVIEW, UNKNOWN and **any synthetic verdict, ALLOW included,** hold the payment before
  scheme submission and open a `FRAUD_REVIEW` case in the existing AML case store. A hold is released
  only by the `resolveFraudHold(RELEASE)` workflow signal; `REJECT`, or no signal within 48 h, rejects
  the payment. **Fail closed**: a hold never expires into a pass, and a case that fails to open still
  ends in rejection on timeout. **Tipping-off**: the fraud reject path sends no customer notification and
  writes no `rejectDetail`; the cause is in the log and in
  `openbank_fraud_enforcement_rejections_total{cause}` only. **STRIDE**: integrity/availability risk of
  a miscalibrated verdict holding or rejecting a legitimate payment (mitigated by the default-off flag and
  shadow calibration on the decision metric first); elevation risk on the release signal, which only a
  Temporal client can send (no HTTP surface added). No new trust boundary, endpoint, DB change or event
  schema change. **Residual**: nothing yet sends the signal when an analyst closes the case, so with
  the flag on every held payment is rejected at 48 h; wiring case resolution to the signal is a
  follow-up before the flag is turned on. Rollback: set the flag to `false` (new holds stop at once;
  payments already waiting keep waiting for their signal or timeout) or revert the PR.

- **2026-10-24** — **Screening, AML case severity and fraud verdict types come from `openbank-libs-fincrime` (ADR-0353, #13435/#13439).** The local copies of `ScreeningPolicy`, `ScreeningMatchStatus`, `ScreeningDecision`, `ScreeningRole`, `ScreeningResult`, the AML case risk level enum (now `AmlCaseSeverity`) and `FraudVerdict` are deleted; the rail uses the one shared definition its producers (sanctions, aml, fraud) also use. Decision logic, the 0.85 block threshold and both fail-closed wire mappings (unknown sanctions status ⇒ ESCALATED ⇒ BLOCK; unknown fraud verdict ⇒ UNKNOWN, never ALLOW) are unchanged — the adapters now call the shared parsers. No wire, DB or Pact change. Rollback: revert the PR.
- **2026-10-24** — **No `PmtTpInf` on the domestic pacs.008, by decision (#13663).** `openbank-libs-iso20022` gained an optional payment-type block; `SchemeGatewayAdapter` passes `paymentTypeInformation = null` explicitly instead of inheriting it. The EPC service level `SEPA` applies to EUR SEPA schemes, not to a domestic clearing transfer, so sending it would misdescribe the payment. The emitted XML is byte-identical to before. **Residual:** the domestic scheme's own priority or instant code (`DomesticPaymentPriority.INSTANT`) is still not stated on the wire; adding it needs the domestic scheme's code list, not an EPC code.
- **2026-10-15** — **Outbound account-service edge: request-derived values no longer reach logs** (CodeQL
  505/506, PR #12717). `AccountServiceClient` — the outbound client edge to account-service — logged the
  IBAN or account id, plus the full throwable, whenever a party/account lookup failed. The warn lines now
  carry only the HTTP status or the exception class name, so a log reader at this trust boundary no longer
  sees a debtor/creditor identifier or a stack trace that embeds one. **STRIDE-I:** shrinks information
  disclosure at the outbound edge; the failure semantics (404 → `null`, other faults → external) are
  unchanged, so no surface, caller, principal or privilege moved. Mitigated by
  `AccountServiceClientLogPrivacyTest`.

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `domestic_payment_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-30** — Fraud verdict mapping (#4403 prerequisite, PR #11614). `FraudScoringAdapter.mapVerdict`
  folded any verdict outside `ALLOW | CHALLENGE | REVIEW | DECLINE` — including a blank one — into
  a non-synthetic `ALLOW`, so an unreadable answer from fraud-service was indistinguishable from a
  clean score at every layer that reads the outcome. `FraudVerdict.UNKNOWN` now names that case,
  counted apart from real and synthetic outcomes (`result="unrecognised"`) with the degraded gauge
  at 0, since the scorer was reachable. **No trust boundary, edge or privilege changed**; the
  verdict is still shadow-only, so payment decisions do not change. The log line records the event;
  the counter feeds `FraudScoringUnrecognisedVerdict`, which warns on an unreadable score.
  Mitigated by `FraudScoringAdapterTest` (an unrecognised and a blank verdict are `UNKNOWN`, never
  a clean `ALLOW`; red against the old mapper).
- **2026-09-26** — **AuthzProducer replaced by the shared libs-runtime OPA PDP producer** (PR
  #10952). The service-local a per-service AuthzProducer (since consolidated into libs-runtime `OpaPolicyDecisionPointProducer`) is deleted;
  `application.yaml` now sets `openbank.authz.opa-pdp-producer.enabled: true` to opt into
  `OpaPolicyDecisionPointProducer` (openbank-libs-runtime), gated by that build
  property (`enableIfMissing = false`), so the wiring stays off for any service that does not set
  it. The producer is NOT `@DefaultBean`: if this service's own `src/main` ever produces a second
  `PolicyDecisionPoint` bean, `quarkusBuild` fails loudly on an ambiguous CDI dependency instead of
  one silently displacing the other. Same `opa.url`/`opa.path`/`opa.timeout-ms` defaults as the deleted producer
  (`http://localhost:8181`, `/v1/data/openbank/rest/allow`, 500 ms) and the same fail-closed
  behaviour on OPA sidecar failure — `OpaSidecarPolicyDecisionPoint` itself is unchanged, only its
  construction site moved from a per-service copy to the shared producer. No new caller, endpoint,
  network edge or privilege; no new trust boundary.

- **2026-09-01** — Added an expand-first, default-OFF delegated-spend binding state machine; no REST
  endpoint or new caller is exposed in this phase. V13 creates the durable PENDING/BOUND/
  FINALIZED_ABSENT projection with full immutable party/resource/money tuple, domain-separated
  Idempotency-Key hash, partial indexes, `NOT VALID` checks and deferred two-way payment FKs. The
  inverse FK uses the exact `(reservation_id,payment_id)` pair rather than reservation alone, so a
  standalone payment can never commit against PENDING; V14
  validates separately. A default-OFF Kafka consumer applies compacted version-1 snapshots by
  monotonic reservationVersion, tolerates clock skew and canonicalizes older nanosecond timestamps
  to the database's microsecond precision before persistence/comparison. A separate default-OFF suspend scheduler
  atomically finalizes old PENDING rows and writes `DELEGATED_SPEND_FINALIZED_ABSENT`; it does not
  call delegation over HTTP and never releases by TTL alone. The workload-only application port
  accepts only a reservation selector, derives grantee identity/delegation/debit owner/account id
  from the local projection, proves the normalized debtor coordinates resolve to that exact account
  and that its current owner is the grantor, then locks/revalidates before
  payment+created-outbox+BOUND commit. An unprovable lookup is retryable and has no write/workflow
  side effects. GitOps adds
  exact future consumer-group ACL and DLQ but intentionally omits the group/offset ConfigMap and any
  activation wiring until a compatible image is pinned. V10's nullable reservation uniqueness is
  the one deliberate table scan (PostgreSQL cannot attach a UNIQUE constraint `NOT VALID`); table
  sizing must be checked before rollout, and its named constraint is the rollback boundary.
  **Risk class:** money-path integrity, confidentiality and availability.
  **Rollback:** disable finalizer, workload seam and consumer in that order; retain/export BOUND and
  FINALIZED_ABSENT evidence, verify no PENDING rows, then drop inverse FK before the binding table.

- **2026-09-01** — Hardened create-payment idempotency from a raw Redis key lookup to a durable,
  actor-bound request fingerprint. Previously, the REST resource queried Redis by the caller-
  supplied key before it parsed or compared the payment command; a reused key could therefore
  return another request's cached response body, while the DB fallback compared only the emerging
  delegation/reservation pair. New payments persist a length-framed canonical SHA-256 of all
  normalized command fields, the authenticated issuer/subject scope, synthetic taint and
  delegation/reservation ids atomically with the payment and outbox. Postgres remains the sole
  authority across replicas; the unique-key race path returns the committed winner only after the
  loser's transaction is rolled back, then verifies its fingerprint. A changed request or legacy
  row with no provable fingerprint returns RFC 9457 media type `application/problem+json`, status
  409 and code `IDEMPOTENCY_KEY_REUSED`; exact replay returns the existing payment and
  `X-Idempotency-Replayed: true`. V11 is an additive nullable metadata-only column plus a
  `NOT VALID`/`VALIDATE` format check; NULL is retained intentionally so legacy replay fails closed
  rather than being falsely backfilled. No endpoint, caller, role or network edge was added.
  V1's global unique key remains deliberately intact through the cutover: this preserves
  fail-closed collision handling at the cost of a bounded cross-scope key-collision DoS; it never
  permits cross-scope replay because the fingerprint comparison happens before any row is returned.
  The former Redis replay contract was 24 hours (`86400` seconds). A pre-cutover NULL-fingerprint
  row inside that window now returns 409 even for a legitimate retry: this is an explicit residual
  availability break chosen over returning another request's response. The caller must not switch
  keys because the first attempt may have committed; status lookup/operator reconciliation decides
  the outcome. There is no flag that re-enables unprovable replay.
  **Risk class:** integrity, confidentiality and bounded cutover availability. **Rollback:** do not
  make Redis or a NULL fingerprint authoritative again. Quiesce creates, keep the additive column
  and constraint, and reconcile every ambiguous request before any image reversal/resubmission;
  reverting to the previous Redis-authoritative behavior requires a separate security decision.

- **2026-08-26** — The existing authenticated initiation edge now carries a bounded synthetic
  classification into the existing `domestic_payment_outbox` event boundary. The resource copies
  it only from the `SyntheticTaintRequestFilter` request property after that filter has accepted a
  configured trusted principal; it does **not** accept a request header, JWT claim, MDC value, or
  an unconfigured caller as synthetic. The property is persisted on the payment-created outbox
  message so an asynchronous consumer can retain the classification instead of treating a canary
  payment as real. This adds no caller, role, OPA grant, endpoint, payment-control bypass, or new
  network edge: authentication, authorisation, SCA, limits, sanctions and fraud remain on the
  normal initiation path. **STRIDE-S/T:** an untrusted caller attempting to label a real payment as
  synthetic is mitigated by the fail-closed filter decision and by copying only that server-side
  property. **Residual risk:** no trusted principal is configured and no downstream regulatory
  exclusion is claimed here; activating either remains a separately reviewed production change.
  Rollback: revert this propagation, which restores the previous default of `synthetic=false`.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or payment-control bypass: sanctions, fraud, limits and SCA continue to run. It prevents a canary payment becoming indistinguishable before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-19** — `ApprovalResource` served only `PATCH /{id}` (decide), so a
  `domestic-payment.transitionStatus` four-eyes decision parked at 202 was discoverable only by
  whoever had been handed its approval id out of band — the ceremony completed only if the two
  operators were already talking, and the 24h Redis TTL then expired the request silently
  otherwise (issue #5679, mirroring sanctions #3472 and ledger). Added
  `GET /api/v1/domestic-payments/approvals` (§4a new I row); no new trust boundary crossed — same
  `RedisApprovalStore`, same role gate shape as the existing decide endpoint, additive-only
  OpenAPI change (1.4.0 -> 1.5.0, ADR-0048). Checked the existing decide endpoint's own authz
  posture while here (verify-by-effect, not by appearance): `opa eval` against the real
  `domestic_payment_rest_ext.rego` bundle confirms `domestic-payment.approval.decide` already
  resolves `allow=true` for `ROLE_OPERATOR` via `operator-domestic-payment-write` (a
  `startswith(input.action, "domestic-payment.")` prefix rule that covers the whole namespace) —
  unlike balance-service, which had no such prefix rule and found its `approval.decide` silently
  ungranted. No authz-matrix gap here.
- **2026-08-17** — Recorded here only because #3931's threat-model-diff gate maps the whole
  `openbank-infra/gitops/components/payments/network-policies.yaml` file to every money-path
  service that lives in this directory, not to the specific block that changed. **No trust
  boundary of this service's own changed**: the diff adds a `lending` ingress peer to
  `transaction-service`'s block in that shared file only — this service's own ingress/egress
  rules are byte-identical before and after. See
  `docs/threat-models/openbank-transaction-service.md` §6 for the edge that actually changed.
- **2026-08-09** — Settlement outage no longer completes the workflow on a non-terminal state
  (#4182). No new trust boundary and no new caller: the outbound edge to transaction-service is
  unchanged, and what changes is what this service does when that edge fails. Previously
  `settlePayment` caught `SettlementUnavailableException` — and, more broadly, every `Exception` —
  and *returned* `SENT_TO_CLEARING`. Temporal drives activity retries off activity failure, so an
  activity that returns is a success: the configured retry policy was structurally unreachable on
  precisely the fault it exists for, and `DomesticPaymentWorkflowImpl.process` completed on a
  business state that is not terminal.
  - **Availability / non-repudiation (STRIDE-D, -R)** is the property at stake. The money left the
    payer's instruction path and was never booked, while the workflow, the API response and every
    tier-1 rule reported success — the only artefact anywhere was one WARN line, and a row that
    stops changing raises nothing. The blanket `catch (Exception)` additionally made a settlement
    *bug* indistinguishable from a planned degradation.
  - **Mitigation**: the activity now fails. `SettlementUnavailableException` is logged at ERROR and
    rethrown; the blanket catch is gone, so any other fault propagates with its own type. The
    workflow therefore retries under its existing policy and, if the fault persists, ends as
    **failed** — a state Temporal surfaces and an operator can re-drive — rather than completed.
  - **Why retrying is safe rather than a duplicate-payment risk**, established from the code and
    not assumed: `SettlementAdapter` sends `idempotencyKey = "domestic-settlement-<paymentId>"`,
    payment-scoped and stable across attempts; transaction-service deduplicates on it by
    early-returning the existing transaction (`TransactionService.initiateTransaction`), which it
    answers as **201 with that transaction** — not 409, and the adapter maps that arm to
    `settled = true` too; and the `SENT_TO_CLEARING` guard makes the activity re-entrant once the
    status write lands. The `HTTP_CONFLICT` branch in `SettlementAdapter` is unreachable today and
    kept only as defence if that service ever starts answering 409.

    One caveat that follows from the early return and is NOT covered: it returns the existing row
    whatever its status, so a first attempt that committed the transaction but died before posting
    hands a retry a `PENDING` transaction as 201, which the adapter reads as `settled = true`. The
    fix belongs in transaction-service; recorded here so the safety argument is not read as wider
    than it is. This is the opposite of the #4218 dispatch
    edge, where no downstream deduplication exists and holding is therefore the correct trade.
  - **Residual risk**: the retry window is unchanged (3 attempts, 10 min schedule-to-close), so a
    multi-hour outage still ends in a failed workflow with the payment in `SENT_TO_CLEARING`. That
    is a visible, re-drivable strand rather than a silent one, but it is still a strand needing a
    human. A resumable state with a sweeper (issue #4182's second suggestion) is deliberately left
    out of scope — it needs a new status and a migration. `DomesticPaymentStrandedGauge` (#3273)
    exports age-in-status and is the reader for it meanwhile.
  - **Rollback**: revert the commit; the previous behaviour was to swallow and return
    `SENT_TO_CLEARING`.

- **2026-08-09** — Duplicate clearing submission closed (#4218). No new trust boundary and no new
  caller: the outbound edge to the scheme gateway (`pacs.008` → clearing-simulator / CERTIS) is the
  same one, and what changes is how many times a single payment may cross it. Previously: **more
  than once.** `submitScheme` wrapped both the outbound call and the follow-up status write in one
  `try/catch`, so a database failure after a successful submit was caught and logged as "holding in
  VALIDATED" — leaving a live clearing item behind a row asserting nothing was sent. A re-drive read
  that row and submitted again. Nothing downstream deduplicates: the `pacs.008` carries no
  idempotency key (only a deterministic `messageId`, which the receiver is free to ignore) and
  `openbank-clearing-simulator` performs no deduplication of any kind.
  - **Integrity (STRIDE-T)** is the property at stake, and it was violated in the worst available
    direction — an unauthorised *duplicate* money movement arising from an internal failure, with
    no external attacker required and no signal beyond one WARN line.
  - **Mitigation**: a `scheme_dispatched_at` marker written before the outbound call and in its own
    transaction, so it outlives any failure of the work that follows; `submitScheme` refuses to
    submit a payment that already carries it. The catch now covers the gateway call only, so a
    failed status write surfaces instead of being reported as "not submitted".
  - **New residual risk, accepted deliberately**: an ambiguous failure (a timeout, where the scheme
    may or may not hold the item) now **strands** the payment in VALIDATED rather than retrying it.
    The marker is cleared only when the gateway proves the request never left this process
    (`ConnectException` / `UnknownHostException`), which keeps the ordinary "scheme is down" case
    re-drivable. For an outbound money instruction a strand an operator can see is the correct
    trade against a duplicate nobody can recall — but it is a strand, it needs a human, and it is
    logged at ERROR for that reason. The partial index added in V8 is the query that finds them.
  - **Not addressed here**: `DomesticPaymentRepositoryImpl.update` still has no compare-and-set and
    the entity no `@Version`, so two concurrent workflows can both write one transition (#4218
    item 3). Pre-existing, independent of this defect, and deliberately left out of a money-path
    fix rather than enlarged into an aggregate-wide locking change.
- **2026-08-07** — ADR-0248 #3: new outbound trust boundary, `domestic-payment-service →
  document-service (GET /api/v1/documents/templates, POST /api/v1/documents/templates/preview,
  OIDC client-credentials)`, plus a new customer-facing endpoint
  `GET /api/v1/domestic-payments/{paymentId}/confirmation` (`@RolesAllowed("ROLE_VIEWER",
  "ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")`, `@Authorize(action=
  "domestic-payment.confirmation.read", resource="#paymentId")`). Renders the payment
  confirmation document **synchronously, only on explicit customer request** — no
  pre-generation off `DomesticPaymentStatusChangedEvent`, no Kafka consumer, nothing cached or
  persisted a second time here or in document-service (document-service's `preview` endpoint is
  the existing non-persisting one; no `Document` row or `document.generated` outbox event is ever
  created for this call). `PaymentConfirmationService` reads the payment's own already-persisted
  record via `DomesticPaymentRepository.findById` and calls neither `save` nor `update` — it
  cannot affect payment status, and 409s (via `PaymentNotSettledMapper`) unless the payment has
  reached `SETTLED`. `PaymentConfirmationRenderAdapter` resolves the current PUBLISHED
  `POTVRZENI_O_PLATBE_CS`/`_EN` template body via `listTemplates`, then merges the payment's own
  data into it via `previewTemplate` — both document-service calls are read-only/non-persisting on
  the document-service side, so a retry can never double-render or double-persist anything.
  **Risk class = availability** (a document-service outage fails only the download itself — never
  payment initiation, status transition, or clearing/settlement — retryable by the customer, no
  data lost) and **confidentiality** (payment amount, debtor/creditor account numbers/bank codes,
  creditor name, and remittance info cross the boundary to document-service in the preview
  request; mitigated by OIDC client-credentials + cluster-internal-only document-service ingress,
  same posture as the existing `fraud-service`/`transaction-service` edges above). **New STRIDE
  rows**: Info disclosure (payment data sent to document-service for a one-shot render, never
  stored there) and Spoofing (a caller other than the payment's own viewer/operator requesting a
  confirmation) — mitigated by the same `@RolesAllowed`/`@Authorize` gate as every other read
  endpoint on this resource. `openapi.yaml` bumped `1.3.0` → `1.4.0` (additive). No DB schema
  change; rollback = revert the endpoint/use-case/adapter commit (document-service's `preview`
  endpoint and its own threat model are unaffected either way).

- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. `Idempotency-Key` on createPayment. The existing guard `require(idempotencyKey.isNotBlank())` could not run for an ABSENT header: this handler is `suspend`, so no intrinsic was emitted and `null.isNotBlank()` threw NPE — the replay control answered 500 in exactly the case it was written for, while a BLANK header correctly gave 400. Now `require(!idempotencyKey.isNullOrBlank())`. This is a control that was partially inoperative, not a new one. No new caller or boundary. Rollback: revert.
- **2026-07-24** — Retire the legacy in-service orchestration; Temporal is the sole orchestrator
  (ADR-0120 Phase 6, issue #1917). `createPayment` no longer branches on `openbank.temporal.enabled`
  (removed) — it always dispatches `DomesticPaymentWorkflow` (screening → shadow fraud scoring → scheme
  submission → settle). The in-service `applyScreening`/`applyFraudGate`/`submitToScheme`/
  `attemptSettlement` flow and its now-unused ports (screening/aml/fraud/scheme/settlement + the
  `schemeSubmissionEnabled`/`fraudEnforcementEnabled` service flags) are deleted; `persistTransition`,
  `buildReceivedPayment`, the server-side transferScope derivation, and the query/transition endpoints
  are unchanged. Worker registration is gated separately by `openbank.domestic.worker.enabled` (default
  true; `%test` false) so @QuarkusTest boot does not connect to an absent Temporal frontend; a test
  `WorkflowClientTestProducer` backs the CDI `WorkflowClient` with an in-process `TestWorkflowEnvironment`.
  **No new trust boundary or external caller** — the same screening/fraud/scheme/settlement steps now run
  inside Temporal activities (each already OIDC-bounded; mTLS is NOT deployed for service-to-service HTTP — the only PeerAuthentication/DestinationRule in the tree is `openbank-infra/k8s/base/istio.yaml`, which no ArgoCD application applies, #1914. Kafka mTLS is real and separate), with the workflow adding durable retries +
  reverse compensation. The prerequisite that the Temporal path was missing shadow fraud scoring was
  fixed in the same change (the `shadowFraudScore` activity is now invoked between validation and scheme
  submission, matching the retired flow). Rollback: revert the commit (the flag + in-service flow return).
  Risk class = **availability/correctness** (durable orchestration replaces a best-effort in-process
  sequence); verified by a sandbox canary (worker registers + polls `openbank-domestic-payments`, real
  payments complete via Temporal end-to-end).
- **2026-07-08** — ADR-0155 rollout (issue #413): wired the four-eyes maker-checker mechanism
  piloted on sepa-payment. New ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`) (`ApprovalStore` via `RedisApprovalStore`) and
  new checker-facing endpoint `PATCH /api/v1/domestic-payments/approvals/{id}`
  (`@RolesAllowed("ROLE_OPERATOR","ROLE_ADMIN","ROLE_PAYMENTS")`,
  `@Authorize(action="domestic-payment.approval.decide")`). Two new exception mappers
  (`SelfApprovalNotAllowedMapper` → 403, `InvalidApprovalStateMapper` → 409). New config key
  `authz.four-eyes.enforce` (default `false`, no behavior change — see §4a). No DB schema
  change; rollback = `authz.four-eyes.enforce=false` (already the default) or revert the commit.

- **2026-06-11** — Added the `openbank.outbox.backlog` domain-metric gauge (PENDING+FAILED outbox
  rows) tagged only by `service="domestic"` (ADR-0077 / ADR-0079), with a `countProcessable()` port
  method. Touches the **I — information disclosure** row: the gauge carries no payment id, IBAN,
  amount, or PII (low-cardinality contract) and is a read-only count refreshed off the scrape thread.
  No new endpoint, data flow, or trust boundary. Risk class = **confidentiality (metric cardinality)**,
  mitigated by `DomesticPaymentOutboxBacklogGaugeTest`. No DB change; rollback = revert the commit.
- **2026-05-30** — Added `domestic_payments_seq`, `domestic_payment_outbox_seq` (Hibernate fix).
  Additive DDL only — no new flow/surface/boundary. Risk class = **availability**, mitigated by
  the `hibernate-sequence-guard` gate (`.github/scripts/check-hibernate-sequence-guard.py`). Rollback: `DROP SEQUENCE`.
- **2026-06-17** — ADR-0084 fraud shadow scoring (observe-only). New outbound trust boundary:
  `domestic-payment → fraud-service (POST /api/v1/fraud/score, OIDC client-credentials)`.
  **Shadow = fail-open and never-enforce**: `DomesticPaymentService.scoreFraudShadow()` wraps the
  call in `try/catch` — any fault (timeout, circuit-open, 5xx) is logged and swallowed; the payment
  outcome is unchanged. `FraudScoringAdapter` applies `@CircuitBreaker` (30% failure ratio) +
  `@Timeout(3 s)`. No retry (avoid double-scoring on the same payment).
  **Risk class = availability** (fault in fraud-service cannot block a payment) and **confidentiality**
  (payment amount, debtor/creditor accounts, currency sent to fraud-service; mitigated by mTLS +
  OIDC client-credentials; fraud-service is internal, cluster-only).
  **DFD update**: added `domestic-payment → fraud-service` edge (see §2). No DB schema change;
  rollback = revert adapter + port commits.
- **2026-06-23** — ADR-0104 D4: real ISO 20022 `pacs.008` submission to Czech CERTIS via
  `clearing-simulator`. New outbound trust boundary: `domestic-payment → clearing-simulator`
  (POST `/api/v1/clearing/credit-transfers`, pacs.008 XML; pacs.002 XML response; OIDC CC).
  BBAN (account number + bank code) converted to Czech IBAN (ISO 13616) before pacs.008 assembly.
  **Flag-gated** (`openbank.domestic.scheme-submission.enabled`, off by default). Fails **closed**:
  gateway unreachable → payment stays VALIDATED. `ACSC` → SENT_TO_CLEARING, `RJCT` → REJECTED with
  mapped reason (`DomesticRejectReason`). **New STRIDE row**: forged `pacs.002` ACSC → mitigated by
  cluster-internal isolation, OIDC CC, schema validation. **Risk class = integrity** (scheme verdict
  gates money-in-flight) and **confidentiality** (IBAN, amount, BIC sent to simulator; mitigated by
  OIDC CC + cluster-only ingress). **DFD update**: added `clearing-simulator` edge (see §2).
  No DB schema change; rollback = flag OFF.
- **2026-06-23** — ADR-0108: settlement via transaction-service after ACSC. New outbound trust boundary:
  `domestic-payment → transaction-service (POST /api/v1/transactions, OIDC CC)`.
  After `clearing-simulator` returns ACSC the `SettlementAdapter` calls `transaction-service` to debit
  the payer's account and book the ledger journal. Idempotency key = `domestic-settlement-<paymentId>`
  prevents double-booking on Temporal retries; HTTP 409 is treated as already-booked success.
  OIDC token acquired explicitly (not via `OidcClientRequestReactiveFilter`) because the filter loses
  Vert.x context on Temporal activity threads. On `SettlementUnavailableException` payment stays in
  `SENT_TO_CLEARING` (fail-safe); Temporal retries via the `settlePayment` activity. Non-Temporal path
  holds in `SENT_TO_CLEARING` on failure; operator intervention (manual settle) is the recovery path.
  **Risk class = integrity** (funds debited on forged ACSC) — mitigated by same OIDC CC + cluster-only
  clearing-simulator ingress as ADR-0104 D4. **New STRIDE rows**: Spoofing (ACSC path) + Tampering
  (double-booking). No DB schema change; rollback = revert `SettlementAdapter`/`SettlementPort` + remove
  `TRANSACTION_SERVICE_URL` from gitops.
- **2026-07-05** — ADR-0122 Phase 2: `build.gradle.kts` now declares `openbank-libs-domain` +
  `openbank-libs-runtime` directly instead of the umbrella `openbank-libs` (which already re-exported
  both via `api()`). Pure Gradle dependency-graph change — no source import changed, no new transitive
  dependency introduced, no behavior change. Attack surface, trust boundaries, and STRIDE rows above are
  unaffected. No DB change; rollback = revert the commit.
- **2026-07-09** — ADR-0084 §4.2 (issue #667): the `domestic-payment → fraud-service` edge added
  2026-06-17 gains an ENFORCEMENT mode, flag-gated by `openbank.domestic.fraud.enforcement-enabled`
  (off by default — same runbook-gated-rollout posture as `authz.four-eyes.enforce`). With the flag
  on, a non-ALLOW verdict now has a real effect: REVIEW/CHALLENGE hold the payment in RECEIVED (a
  `FRAUD_REVIEW` case is opened via the existing `AmlCasePort`/aml-service case store — reused, not a
  new case-management system) for manual release; DECLINE rejects the payment outright
  (`DomesticRejectReason.FRAUD_SUSPECTED`). With the flag off, or verdict ALLOW, behavior is
  byte-for-byte identical to the shadow-only path. **No new trust boundary or data flow** — the same
  `fraud-service` call, same fail-open adapter contract (an unreachable fraud-service still scores
  ALLOW, so this gate can only ever add friction, never remove availability). **Risk class = integrity**
  (a miscalibrated non-ALLOW verdict can hold or reject a legitimate payment) — mitigated by the
  default-off flag: ADR-0084 itself discloses the v3/v4 thresholds as "first-pass, non-calibrated
  figures... pending shadow-mode data and risk-team input", so enforcement stays a deliberate,
  separately-reviewed flip, not bundled with this change. No DB schema change (the AML case store's
  `alertCode` column already accepts arbitrary values); rollback = flip the flag back to `false` or
  revert the commit.
- **2026-08-09** — **Retraction of the 2026-07-09 entry above, plus fraud-scoring observability
  (issue #4221).** The ENFORCEMENT mode credited on 2026-07-09 **does not exist**: the code it
  describes (`DomesticPaymentService.applyFraudGate` and the `fraudEnforcementEnabled` flag) was
  deleted on 2026-07-24 by the Temporal migration in the entry above, which carried over only the
  shadow scoring activity. The `openbank.domestic.fraud.enforcement-enabled` key survived with no
  reader anywhere in `src/main/kotlin`, so this threat model has credited an absent mitigation since
  that migration, and the documented runbook flip would have been a no-op. The key is removed here;
  restoring enforcement needs a workflow-level decision path and a hold state, tracked in #4403.
  **Treat the fraud gate as SHADOW-ONLY** — a non-ALLOW verdict is logged and the payment proceeds.
  Landed in the same change: a synthetic (fail-open) verdict is now distinguishable from a real one
  at the outcome (`FraudScoreOutcome.synthetic`), in the per-payment log line, and in the
  `openbank_fraud_scoring_degraded` gauge / `openbank_fraud_scoring_outcomes_total` counters, with
  alerts in `gitops/components/payments/prometheus-rules.yaml`. The adapter also now contains an
  `Error` rather than letting it escape the fail-open path. **Risk class = detectability** — no
  behaviour, boundary, data flow or DB schema changes; the fail-open posture is unchanged and
  deliberate (the verdict is observed, never enforced). This is a correction of the record and an
  added signal, not a new control. Rollback = revert the commit.

- **2026-08-02** — **New inbound trust edge: the `delegation` namespace.** `#3414` added
  `delegation` as an allowed ingress peer in this component's `network-policies.yaml`, so
  `delegation-service` can now reach this service's API from inside the cluster. A NetworkPolicy is
  coarse — it decides *reach*, not *permission* — so the actual authorization is unchanged and still
  rests on OIDC (`@RolesAllowed`) plus the OPA sidecar (ADR-0034); this edge widens who may attempt a
  call, not who may succeed. Risk class = **elevation of privilege** if a policy gap exists on an
  endpoint that previously had no in-cluster caller: network reach was an implicit second control for
  such endpoints and is now gone for this peer. Per ADR-0232 delegation-service holds
  `DelegationGrant` and enforcement stays with the product services, which build their own local
  projection — so a compromised or buggy delegation-service should not be able to grant access it
  never had, and that property is the mitigation this edge depends on. Rollback: drop the
  `namespaceSelector` entry for `delegation`. Recorded here because #3431's measurement showed this
  change landed with no threat-model update.

- **2026-08-02** — **New outbound trust edge: `account-service` party lookup.** `d949ce9ef` added
  `AccountServiceClient.getById` (`GET /api/v1/accounts/{accountId}`) and wired `AmlCaseAdapter` to
  call it with an OIDC client-credentials token, so an AML case carries the debtor's *party* id
  rather than an account id (ADR-0032 follow-up, #3274). Risk class = **information disclosure**
  (account→party linkage now crosses a service boundary) and **availability** (a second synchronous
  dependency on the AML-case path). Mitigations already in the code: the call is bearer-authenticated
  per request; every failure path is caught and returns `null`, so a lookup outage degrades the case
  record rather than blocking the payment; and a 404 is deliberately not logged as a warning, so a
  missing account is not treated as an error. Residual: `null` is indistinguishable between "no such
  account" and "lookup failed", so a sustained outage silently reintroduces cases without a party id
  — the exact condition #3274 exists to fix. Rollback: revert; the adapter's previous behaviour was
  to store the account id in `partyId`. Recorded here because #3431's measurement showed this change
  landed with no threat-model update.

- **2026-08-06** — **Error-envelope disclosure: `ApiError.timestamp` now carries a real
  clock reading.** `#3874` — the shared `ApiError` envelope (openbank-libs-domain) defaulted
  `timestamp` to `Instant.EPOCH` and no call site passed it, so every error this service served
  carried `1970-01-01T00:00:00Z`. The field is now a required constructor argument, stamped
  `Instant.now()` at construction in this service's mappers. **Risk class = information
  disclosure**, and it is a deliberate, bounded increase: error responses now reveal the server's
  wall-clock time to any caller who can provoke an error, including an unauthenticated one on
  endpoints that answer 401/403 through this envelope. Assessed as acceptable — the value is
  second-resolution UTC already implied by the HTTP `Date` header on the same response, so it
  discloses nothing a caller could not already read, and it is what makes the envelope's own
  instruction ("contact support with traceId=…") actionable by letting support bind a trace to a
  moment. No new field, no new endpoint, no authorization or ingress change; the response SHAPE is
  unchanged (`string`/`date-time`), so no API-contract bump under ADR-0048. Not a timing oracle:
  the stamp is taken when the error object is built, not measured against request start, so it
  does not expose per-request processing duration. Rollback: revert; the field is
  serialisation-only and nothing persists it.

- **2026-09-13** — **Additive lifecycle evidence contract for ADR-0306.**
  `domestic_payments.aggregate_revision` starts at 1 and every valid transition increments it while
  holding a pessimistic row lock. The aggregate update and status event remain in the same existing
  transaction, so the emitted revision names the committed state. Created and status-changed payloads
  expose the additive optional `aggregateRevision`; optionality preserves retained pre-1.2 records,
  while new writers always populate it. Context-service consumes the topic asynchronously with its own
  group, mTLS ACL and DLQ and stores only payment id, status, event time and revision as restricted
  evidence. It receives no account number, party name, amount or narrative in its projection model and
  adds no synchronous payment-path dependency. Risk class is integrity and availability: the row lock
  serializes concurrent transitions, the revision makes replay ordering explicit, and context-service
  failure can only stale the investigative view. Rollback stops that consumer first; the additive
  column can be dropped only before any V17 writer runs, as recorded in the migration.

- **2026-09-20** — **No boundary change for this service.** Recorded because
  `openbank-infra/gitops/components/payments/payments-services.yaml` is a shared multi-service
  manifest and the threat-model gate attributes a Deployment/Rollout hunk in it to every money-path
  service whose name appears in the file, not to the workload the hunk actually sits in. The change
  in question belongs to the co-tenant **clearing-service** Rollout: a `LEDGER_SERVICE_URL` pointing
  at ledger-service's new mTLS listener, plus the client-certificate volume it needs.
  domestic-payment's own container spec, ports, identity, privilege, NetworkPolicy and rest-clients
  were byte-identical to `main` as of that change; the entry below is this service's own,
  separate outbound edge. **Risk class:** none — no surface, principal, action or data flow of
  this service is touched. Nothing to roll back here.

- **2026-09-20** — **New outbound edge: document-service over private-CA mTLS (8443).** `PaymentConfirmationRenderAdapter`
  now reaches `document-service.documents.svc:8443` with the client certificate `domestic-payment-internal-tls`
  (`%prod` TLS bucket `document-authority`, TLSv1.3). Previously `DOCUMENT_SERVICE_URL` was unset in
  gitops and the client dialled `localhost:8143` inside this pod, so the render path never left the
  process (#10383). No new inbound edge, no new principal, no money mutation: the call is a read of
  template metadata plus a preview render. **Risk class:** confidentiality of the rendered payment
  confirmation in transit, now protected by mutual TLS rather than plaintext. Rollback: drop
  `DOCUMENT_SERVICE_URL` and the `document-tls` volume.

- **2026-09-20** — **No boundary change for this service** (second shared-manifest attribution; see
  the entry above for the mechanism). This PR adds transaction-service's private-CA mTLS listener
  (8443) to the co-tenant transaction-service Rollout in
  `openbank-infra/gitops/components/payments/payments-services.yaml`, and the regenerated
  `network-policies.yaml` gains an `interest` + 8443 ingress rule scoped to
  `transaction-service-ingress-allow-list`. domestic-payment's own Rollout, ports, identity,
  privilege and rest-clients are byte-identical to `main`, and its own ingress allow-list is
  unchanged — the policy file is shared per component directory, not per workload. **Risk class:**
  none for this service. Nothing to roll back here.

- **2026-09-20** — **No boundary change for this service** (third shared-manifest attribution; see
  the entries above for the mechanism). This PR adds transaction-service's CLIENT certificate for
  its outbound fx-service call — a `fx-tls` volume and mount on the co-tenant transaction-service
  Rollout in `openbank-infra/gitops/components/payments/payments-services.yaml`, plus
  `FX_SERVICE_URL`. domestic-payment's own Rollout, ports, identity, privilege and rest-clients are
  byte-identical to `main`. **Risk class:** none for this service. Nothing to roll back here.

- **2026-09-21** — **No boundary change for this service** (shared-manifest attribution, same
  mechanism as the entries above). #10486 batch 1 adds an `OIDC_M2M_CLIENT_SECRET` env ref to the
  co-tenant sepa-payment, clearing-service and standing-order-service Rollouts in
  `openbank-infra/gitops/components/payments/payments-services.yaml` and restamps the transaction
  and sepa-payment policy checksums. domestic-payment still authenticates as the shared
  `openbank-services` client; its Rollout, identity and rest-clients are byte-identical to `main`.
  **Risk class:** none for this service. Nothing to roll back here.
- **2026-09-21** — **Own machine identity for the settlement booking (#10486 batch 2).** `SettlementAdapter` now resolves the NAMED oidc-client `m2m` (`@NamedOidcClient`), Keycloak client `openbank-domestic-payment` (`ROLE_API` only); transaction-service grants it exactly `transaction.create` (`service-domestic-payment-transaction-create`). `AccountServiceClient` (the in-house creditor lookup, a read) stays on the shared client. **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/domestic-payment` (`client_secret`), projected by the `domestic-payment-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-09-21** — **AML case open moves to the service's own machine identity (#10486 batch 3).** `AmlServiceClient` (`POST /api/v1/aml/cases`) now mints its bearer from the NAMED oidc-client `m2m` the service already has for its money-path booking, Keycloak client `openbank-domestic-payment` (`ROLE_API` only), instead of the shared `openbank-services` client. aml-service admits it by identity: `@RolesAllowed` on `createCase` gains `ROLE_API`, `@Authorize("amlCase.create")` is added with the rego rule `service-aml-case-create-m2m`, and because aml-service runs `AUTHZ_ENFORCE=false` a Kotlin check (`requireNamedMachineCaller`) refuses any ROLE_API-only caller not on its four-principal list. **STRIDE-S/E:** no new credential; the existing `m2m` secret now also reaches `amlCase.create` and nothing else new. **Repudiation improves:** a referred case now names this service. **Availability:** unchanged path; if the named client were missing the call would fail and the screening gate's existing failure handling applies, exactly as for a shared-client outage. Rollback: revert the commit (the client returns to the shared token).
- **2026-09-21** — **No boundary change for this service** (shared-manifest attribution). #10486 batch 5 restamps the transaction-service policy checksum in `openbank-infra/gitops/components/payments/payments-services.yaml` after adding a transaction read rule for party-service. domestic-payment's Rollout, identity, rest-clients and OPA grants are unchanged. Nothing to roll back here.
- **2026-09-21** — **No boundary change for this service** (shared-manifest attribution). #10486 batch 6 restamps the card-issuance policy checksum in `openbank-infra/gitops/components/payments/payments-services.yaml` after adding two card read rules. domestic-payment's Rollout, identity, rest-clients and OPA grants are unchanged. Nothing to roll back here.
- **2026-09-21** — **No grant for mcp-service's payment confirmation (#10486 batch 7), plus shared-manifest attribution.** mcp-service's `DomesticPaymentServiceClient` now presents `service-account-openbank-mcp` (`ROLE_API` only). domestic-payment grants it nothing and its RBAC is unchanged, for the same reason as sepa-payment: no charter holds `query.payment_confirmation.readonly`. The same PR restamps the sepa-instant and transaction policy checksums in `payments-services.yaml`. Nothing to roll back here.

- **2026-09-27** — **ApprovalResource migrated onto ApprovalEndpointSupport (#10917/#11031/#11062),
  no wire change.** The maker-checker four-eyes endpoints (`GET .../approvals`,
  `PATCH .../approvals/{id}`) now delegate their body — limit clamping, the null-body-is-400
  guard (#3029), unknown-id-is-404, checker-identity resolution and the self-approval refusal — to
  the shared `ApprovalEndpointSupport` (libs-runtime). Only the `@Path`/`@RolesAllowed`/
  `@Authorize` annotations and the Quarkus resource class stay per-service. Paths, roles, status
  codes and JSON field names are unchanged; ApprovalResourceMappingTest (since replaced by the shared `ApprovalEndpointConformance` suite) covers the mapping.
  **Risk class:** none — response-plumbing de-duplication only; the self-approval check (a maker
  cannot approve their own request) is preserved verbatim in the shared implementation, and a
  maker-cannot-approve-own test exists for this service. Rollback: revert to the inline
  implementation this PR replaces.
- **2026-09-27** — **Exception-mapper consolidation (#10911/#11059 phase 3, money-path), no wire
  change.** DomesticPaymentNotFoundMapper/InvalidDomesticPaymentStateTransitionMapper — deleted: no
  declaration remains (both names still appear in comments elsewhere, e.g.
  `ExceptionMappers.kt`'s detekt baseline entry, which document the deletion rather than contradict
  it). `DomesticPaymentNotFoundException`/`InvalidDomesticPaymentStateTransitionException` now
  extend `com.openbank.libs.domain.error.ResourceNotFoundException`/`ResourceConflictException`,
  handled by libs-runtime's `ResourceNotFoundExceptionMapper`/`ResourceConflictExceptionMapper`
  (added, unused, by #10923). Both already used the base's default codes
  (`NOT_FOUND`/`CONFLICT`), so status, `code` and `message` are byte-identical to the deleted
  mappers' output — verified by `DomesticPaymentExceptionMapperEquivalenceTest`. Only `traceId`'s
  source changes (`Ids.randomId()` → the correlation MDC), which #10911 phase 1 established is not
  part of the wire contract. `DomesticPaymentIdempotencyConflictMapper` (a distinct
  `application/problem+json` body shape) and `PaymentNotSettledMapper`/
  `PaymentConfirmationRenderMapper` are untouched. **Risk class:** none — response-plumbing
  de-duplication only; the payment workflow, delegated-spend binding and Temporal orchestration
  are untouched. Rollback: restore the deleted mapper classes and revert the exception base
  classes.

- **2026-09-28** — **`ApprovalEndpointSupport.decide()` now resolves the checker identity lazily,
  after the null-body check (#11047/#11061).** The prior parameter was a bare `SecurityIdentity`,
  which looked like it deferred `checkerId()` resolution past `requireNotNull(request)` but did
  not: Kotlin evaluates a call's argument expressions before the function body runs, so passing a
  caller's `lateinit var identity` as that argument threw UninitializedPropertyAccessException at
  the call site whenever the body was null — before `decide()` ever reached its own null-body
  guard, inverting the documented and tested "null body rejected before any identity is resolved"
  contract (`ApprovalNullBodyTest`, #3029). `decide()` now takes an
  `identityProvider: () -> SecurityIdentity` supplier; this service's call site is migrated to
  `support.decide(id, request) { identity }`, and the supplier is invoked only after
  `requireNotNull(request)` returns. **Risk class:** none — fixes an incorrect 500
  (uninitialized-property crash) on a malformed request back to the intended 400; no endpoint,
  authorization, self-approval or wire-shape change. Rollback: revert to the eager
  `SecurityIdentity` parameter.
- **2026-09-13** — **Settlement audit edge in the shared payments manifest.**
  The settlement producer now publishes state events using its own Kafka identity and
  topic ACL. The shared `payments-services.yaml` also holds this service's workload; a
  parsed resource comparison confirms that only the settlement Rollout changes. This
  service receives no new credential mount, Kafka grant, ingress or environment value.
  The added event exposes settlement account identifiers and amounts to the audit
  consumer, as assessed in [the settlement threat model](openbank-settlement-service.md).
  A broker acknowledgement does not establish payment finality or audit persistence;
  upstream payment status must continue to follow the existing settlement protocol.
  Rollback removes the settlement relay configuration while retaining its pending outbox
  rows for recovery; no payment-service schema rollback is required.
- **2026-10-02** — **Settlement-amount rounding named as `RoundingPolicy.LEDGER_POSTING` (ADR-0318, #11771),
  no boundary change.** `SettlementAdapter` (the outbound settlement-booking edge) normalises the
  payment amount to the currency's minor units with `RoundingPolicy.LEDGER_POSTING.mode` instead of
  an inline `RoundingMode.HALF_UP`; the policy's mode is HALF_UP, so the amount sent across the
  edge is byte-identical (pinned by `SettlementAdapterTest`). Endpoint, identity, payload shape and
  grants are unchanged. **STRIDE-T:** none new — the rounding rule is now a single named policy
  rather than a literal, so a later change to it is one reviewed edit instead of a silent drift
  between call sites. Rollback: revert the commit.
- **2026-10-04** — **Kernel `Money` built at the create boundary (#11604).** `POST /api/v1/domestic-payments`
  builds `Money.parseInbound(amount, currency)` and requires it to be strictly positive in the request
  DTO, before the use case looks up or binds the `Idempotency-Key`; the command and the domain carry
  `Money`. **STRIDE-T (closed):** on `main` before this change the service accepted, persisted,
  announced (`domestic.payment.created`) and started a workflow for a zero or negative amount, an
  unknown currency (`XYZ`, `XAU`) and a sub-haléř amount (`100.005 CZK`, later rounded HALF_UP by the
  settlement edge). All are now a 400 problem (`AMOUNT_SCALE_EXCEEDED` / `CURRENCY_UNSUPPORTED` /
  `VALIDATION_ERROR`) with no row, no outbox event and the key left free. **Unchanged:** the
  `NUMERIC(20,6)` column (no migration — sandbox holds 43 CZK rows, all at haléř scale and positive);
  the replay fingerprint, pinned byte-identical to the pre-Money digest; the settlement amount, which
  is now the Money amount itself (the removed `LEDGER_POSTING` rescale was a no-op for every amount
  Money can hold). Reads, events and the confirmation document serialise at the currency scale
  (`100.50`, not `100.500000`), numerically equal. **Follow-up #12059:**
  `DomesticSchemeRules.requireSchemeCurrency` now refuses every valid non-CZK amount before the
  Idempotency-Key is bound, including technical-account submissions. The rejected currency is not
  echoed to the caller; a corrected CZK retry remains possible. Rollback: revert the rule and its
  documented API contract together.

## 2026-10-04 — Staged Envoy Gateway public edge (ADR-0324 Phase 4)

The `payments-api` HTTPRoute stages `/api/v1/domestic-payments` beside the live nginx
Ingress. The generated `domestic-payment-ingress-allow-list` adds the
`envoy-gateway-system` peer on TCP 8116 and keeps ingress-nginx. DNS and the service's
OIDC, OPA, idempotency, SCA and payment decisions do not change in this staging step.

**D1 residual risk at cutover:** nginx's limit of ten concurrent connections per client
IP is replaced by a 20/s per-client request rate, a per-backend circuit breaker and a
listener-wide connection limit staged separately. A single client can hold more than ten
slow connections and contend with other domestic-payment callers for the listener budget.
Verify the listener policy and the expected 401/429 responses on the Gateway address
before moving DNS. Roll back the four `api.open-bank.tech` routes together to nginx;
its Ingress and NetworkPolicy peer remain until Phase 5.

- **2026-10-04** — **AML outbound mTLS boundary (#12106).** The production AML REST client in `domestic-payment` now selects
  the named `aml-authority` TLS bucket: it presents a client certificate, trusts the AML
  private CA and uses TLS 1.3 to the client-authenticated AML listener on port 8443.
  The deployment changes the client's URL and mounts the certificate material; dev and
  test HTTP fixtures retain their old transport. **STRIDE-S/T/I:** the TLS handshake
  authenticates the caller and server and protects requests and responses in transit;
  a missing, expired or wrong-CA certificate must fail the connection rather than fall
  back to plaintext. **Residual boundary:** AML keeps HTTP 8117 for readiness, Admin UI discovery and
  the security scanner. Its opt-in per-port NetworkPolicy admits migrated caller
  namespaces only on 8443; Admin UI and the scanner still reach 8117, and same-namespace
  traffic remains permitted. This enforces the migrated cross-namespace path but does
  not make every AML HTTP access mTLS. A successful readiness probe or local HTTP test
  therefore does not prove the production handshake.
  Rollout verification must exercise this caller against 8443 with valid and invalid
  client certificates and check that failures do not reroute to HTTP. Rollback restores
  the previous client URL/configuration while the AML listener remains available.

## Business payment draft API (slice 6, draft storage only)

The new company batch API stores unsubmitted domestic CZK instructions. Customer-edge derives the
company from a verified human `X-Acting-For` mandate and forwards it under its own service token.
The domestic service accepts this route only from that edge service identity; it uses the company
scope in every read and update query and stores the human actor for audit attribution. A guessed
batch UUID under another company returns 404. The company and actor are never accepted from the
request body. At most 100 items and 20 returned items per detail page bound resource use. Unique
company-scoped idempotency keys and a durable request hash prevent altered replay after restart;
revisions prevent a concurrent replacement from silently overwriting another edit.

This route cannot submit, sign, release, or call a payment rail. The later money-moving slice must
freeze the ordered snapshot, check debtor-account ownership and the live mandate at submit and
release, bind SCA and co-signatures to that hash, persist an outbox dispatch key per item, and
reconcile ambiguous rail responses. Those controls are not implied by the draft state.

Rollback: remove the edge route, then the domestic route. Keep the table while draft retention is
resolved; do not drop customer drafts during code rollback.

Draft item replacement records the verified editing human alongside the company and revision. A
replayed creation key is checked against its persisted fingerprint before item validation, so an
altered parseable body cannot change a conflict into an unrelated validation response.

## Pension integration boundary (ADR-0334/0335, #12435)

**Pension payout initiation.** This integration adds the `pension` namespace to `domestic-payment-ingress-allow-list`.
That grants namespace-wide network reachability to the selected provider pods; it does not
restrict traffic to one workload and does not grant an application action. The pension REST
client uses its own `openbank-pension` client-credentials identity for `POST /api/v1/domestic-payments`.

**Threat and required controls.** A compromised caller can attempt beneficiary or amount substitution and duplicate payout initiation. Preserve provider-side account ownership and payment validation, and the Idempotency-Key replay/conflict rules; network admission is not payout approval.
Compromise of any admitted namespace workload is therefore a network threat, while compromise
of the pension client credential reaches whichever actions its provider authorization permits.
Keep token validation, identity-scoped authorization and the provider's domain checks enabled.

**Rollout dependency and proof limits.** The integration depends on #12419 for scoped downstream
authorization; the allow-list change alone does not prove that grant is deployed or correct.
Review the corresponding provider grant and negative caller/ownership tests before enabling
this integration. Consumer contracts pin request/response shape; they do not prove a live token
or account entitlement. No live deployment verification is claimed by this documentation update.
## 2026-10-09 — Scoped payment initiator: pension-service (ADR-0335 D5)

**2026-10-11 identity hardening (#12448):** The scoped pension branch no longer trusts
`SecurityIdentity.principal.name` by itself. `ServiceAccountIdentity.isPrincipal` requires a
Quarkus-verified JWT principal with nonblank subject, `azp=openbank-pension`, and
`preferred_username=service-account-openbank-pension`; a forged matching username with a
different or absent `azp` cannot select the pension debtor account. **STRIDE S/E:** this narrows
the inbound caller trust boundary without changing the configured account, OPA action or
downstream payment checks. Existing staff-role handling is separate. Residual: compromise of
the actual pension client credential still permits the scoped payout path; account restriction,
screening and idempotency remain necessary. Rollback of this hardening would reintroduce the
username-only impersonation path and is not a safe operational fallback.

`POST /api/v1/domestic-payments` now admits `ROLE_API` in `@RolesAllowed`. That change on its own
would let any machine holding `ROLE_API` reach the money path, so the domain confines every
ROLE_API-only caller:

- **Elevation of privilege / Tampering:** `service-account-openbank-pension`, declared in
  `rules.yaml: scoped_payment_initiators`, may pay only **from** the account configured under
  `openbank.domestic-payment.scoped-initiators.pension.debtor-account-id`, the pension payout
  account. An unset value permits nothing. Any other ROLE_API-only principal is `Undeclared` and
  may pay from no account. Both refusals are a 403 raised before the idempotency lookup or any
  persistence (`DomesticPaymentServiceTest`). OPA, through `service-scoped-payment-initiator`
  reading the same register, admits pension to `domestic-payment.create` only. Staff and the
  operator-role edge are unchanged.
- **Residual:** a stolen pension credential can still pay **out of the pension payout account**
  to any CZK creditor. That is the account's purpose. Sanctions screening, fraud scoring, the
  scheme rules and per-step idempotency still apply to every such payment. Payout limits, or a
  creditor allow-list from pension's own records, would narrow it further and belong to
  pension-service.

### Scoped debtor coordinate binding

A scoped initiator must supply its configured debtor account identifier. Before any
idempotency lookup, persistence or workflow start, the normalized account number and
bank code are resolved through the existing account lookup and must match that identifier.
Missing or mismatched resolution fails closed. General initiators retain their existing flow.

### Provider TLS build and rollout

The production build requires client certificates for an HTTPS listener when its server
key material is configured. This property is fixed at build time; setting only a runtime
environment variable cannot upgrade an image built without it. Preserve the HTTP listener
during rollout. First publish a compatible signed provider image, then configure the
private-CA listener and certificate rotation, and finally switch pension callers to HTTPS.
OIDC and policy checks continue to authorize business operations independently of TLS trust.
Roll back caller URLs before removing the provider listener or reverting its image.

## Parallel private-CA listener preparation

The GitOps workload prepares an additional TLS 1.3 listener on port 8443 using a
separate server-auth Certificate signed by `openbank-ca`, DNS SANs matching the
Service name, and a read-only certificate/key/CA mount. Client certificates are
required; existing OIDC and business authorization remain required independently.
The HTTP listener remains for existing callers. Pension's HTTP URL is retained
until the reviewed listener rollout and client configuration are verified, after
which its HTTPS cutover must regenerate the port-scoped network policies. Current
policy generation also admits the admin BFF on the
new port; this does not grant a client certificate or bypass application policy.
Certificate issuance must precede workload rollout. Rollback removes the parallel
listener preparation while existing HTTP callers remain unchanged; after caller
cutover, revert caller URLs and policies before removing the listener.

## Verified initiator identity (#12448, PR #12538)

- **Spoofing / Elevation of privilege:** `InitiatorScopes` no longer trusts the principal NAME,
  which Quarkus derives from a username claim. The pension scoped initiator is recognised only
  through `ServiceAccountIdentity.isPrincipal` (verified JWT, `azp` = the client,
  `preferred_username` = `service-account-<azp>`); customer-edge's general initiation is
  admitted only for that verified edge service-account with `ROLE_OPERATOR`.
- Staff roles (`ROLE_OPERATOR`, `ROLE_ADMIN`, `ROLE_PAYMENTS`) grant general initiation only
  with a verified interactive human token (`ServiceAccountIdentity.isHumanStaff`). A machine
  token that holds a staff role in some realm resolves to `Undeclared` and fails closed.
- **Rollback:** reverting the class restores name-based matching; no schema or data change.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-22** — **Transaction-service edge moved to the generated client; bookings bound to the request (#13224, #13217, #13225).** `SettlementAdapter` calls transaction-service through the shared `TransactionClient` facade over the generated `TransactionsApi` (ADR-0319). **Spoofing:** the bearer is no longer minted by hand. `TransactionServiceClient` carries `@OidcClientFilter("m2m")`, so it is the same named Keycloak client `openbank-domestic-payment` with the same grant (`transaction.create`). `DomesticTransactionClientWorkerThreadIT` proves that the m2m bearer reaches the wire from a non-Vert.x thread through the activity wrapper. **Tampering / repudiation:** settlement is confirmed only by HTTP 201 with a COMPLETED transaction whose type, source and (when requested) target account, amount, currency, rail and instruction type match the request. Every other answer fails the activity, so Temporal retries and the payment stays SENT_TO_CLEARING. A 409 no longer reads as "already booked". Uncertain completions retry under the same `domestic-settlement-<paymentId>` key and never produce a second booking. No new endpoint, caller, privilege, credential or event. Rollback: revert the commit.

- **2026-10-23** — **Durable outbound booking visibility (#13623, source candidate).** The existing revision check and row lock atomically record first booking-due time at accepted `SENT_TO_CLEARING` with its status/outbox write. No transaction-service call occurs under that lock. Only the activity's strictly validated completed transaction identity reaches the dedicated completion write; proof, identity, `SETTLED` and outbox commit together. Generic lifecycle writes preserve pending markers and cannot certify coverage. Existing nullable coverage remains unknown in every historical business state without backfill; bypassing tracking cannot make later terminal states appear proven. Metrics expose tracked pending age as a lower bound and unknown coverage separately, with only a bounded rail label. No payment/account/transaction identifier is a metric label. Retry identity, authorization, business transition rules and the existing stranded gauge are unchanged. **Limits:** source/test additions do not establish runtime compatibility or historical reconciliation; SLA thresholds and recovery policy remain pending. **Rollback:** roll back readers/writers while retaining V19 columns and booking evidence; do not drop/truncate evidence or rotate keys to clear pending work.

- **2026-10-23** — **Unsettled-booking alert and operator re-drive (#13623).** `DomesticPaymentBookingUnsettled` pages when the oldest open booking clock passes 1h (≈12 capped Temporal retries), so a deterministic transaction-service answer (replayed mismatch, FAILED, 409) no longer waits out the 7-day schedule-to-close unseen. Runbook `docs/runbooks/0032-payment-rail-unsettled-booking.md`: read the row under `domestic-settlement-<paymentId>` in transaction-db (read-only), then reconcile, reverse (four-eyes `transaction.reverse`) or re-drive by Temporal reset to just before the `settlePayment` activity, which is re-entrant for `SENT_TO_CLEARING` and never resubmits to clearing. **Threats addressed:** silent loss (an unbooked outbound payment now pages); double booking stays impossible because the key never changes. **Residual:** no in-band reconciliation marker after an out-of-band correction; such a payment is silenced with a ticket. Alert labels carry no identifiers. No code, authorization or retry-policy change in this service.


- **2026-11-04** — **The TLS listener no longer accepts a client certificate as a login (#12511).** `client-auth: required` also registers Quarkus's mTLS authentication mechanism, so any certificate the private CA signed became an authenticated `SecurityIdentity` with no bearer. `%prod` now restricts `/api/*` to `auth-mechanism: bearer` with `policy: authenticated` (GET `/api/v1/info` and `/api/v1/config` stay public metadata), so the certificate is transport authentication only and the OIDC bearer is the only identity a route or OPA sees, identically on both listeners. **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every caller already sends its own bearer. Proven by `DomesticPaymentListenerAuthParityIT` (production listener shape, real HTTP) and gated by `mtls-bearer-only`. **Rollback:** revert the commit (re-opens the path).


### Reserved fraud-review case identity (#15066)

The AML create boundary reserves `aml-*-FRAUD_REVIEW` keys for the domestic-payment
service's own authenticated service account. It checks the existing verified client identity
before looking up or reserving an idempotent response; a staff role or another otherwise
permitted payment/FX machine identity does not grant this namespace. The guard uses the
same unmodified key that reaches Redis and the durable case store. It changes neither the
rail's case key nor the fraud hold/decision workflow.

The boundary is implemented in
`openbank-aml-service/src/main/kotlin/com/openbank/aml/infrastructure/rest/AmlCaseResource.kt`.
Regression scenarios in
`openbank-aml-service/src/test/kotlin/com/openbank/aml/it/AmlCaseCreateIdempotencyFingerprintIT.kt`
exercise real HTTP, PostgreSQL and Redis: refused creation without a row or idempotency marker,
refused stored replay, and the domestic-payment caller's create/retry path. Ordinary-key
fingerprint and retry scenarios remain in the same suite. Execution results belong to the
exact-head AML Services CI evidence, not the domestic-payment test envelope or this prose.
This prevents new squatting through this boundary; it does not attest historical case ownership,
perform remediation or enable fraud enforcement. Hold timeout remains fail closed.

### Customer submission lookup (issue #12317)

- **Spoofing and disclosure.** Only the verified customer-edge service account may assert the
  submission scope or query it. Customer-edge derives the digest from the authenticated human,
  effective party, debit account and the actual delegation grant. It revalidates the business
  context and owner/grant for each lookup. The provider checks the account, key and scope in one
  query and returns only the identifier and lifecycle state. Key stays in the request header, and
  the response is non-cacheable. Missing, legacy, foreign and unverifiable submissions all yield
  `UNKNOWN` on the customer route.
- **Integrity and replay.** The new scope is immutable and written in the original payment
  transaction. Both the initial key lookup and unique-constraint race winner compare the existing
  payload fingerprint and scope. A mismatch, including scoped versus unscoped, cannot replay or
  create a second payment. No status read changes the payment or consumes SCA.
- **Deployment and rollback.** Deploy domestic-payment (including the additive nullable column)
  ahead of customer-edge. Legacy submissions have no proven customer binding. For rollback,
  revert customer-edge first and preserve the new column. Existing scoped rows stay protected
  against unscoped replay even with older provider code, because the persisted request fingerprint
  includes the scope. Co-signature approval requests use a
  different rail key, and a pre-persistence refusal has no durable receipt. Lookup leaves both
  outcomes unresolved for the original key.

### Reservation-bound delegated create (#16000 part 3)

`POST /api/v1/domestic-payments/delegated` creates a delegated payment bound to its delegation-service
spend reservation, so the payment's terminal outcome (not customer-edge's HTTP 2xx) settles the
reservation.

- **Spoofing.** Only the verified customer-edge service account may call it: `azp` must name the
  client and `preferred_username` must be that client's own service account. A forged username on
  another client, a customer token and every other service account are refused 403 before any
  projection read. No header or body field contributes to identity. The new action
  `domestic-payment.createDelegated` is ALSO admitted by today's `operator-domestic-payment-write`
  prefix rule to any ROLE_OPERATOR human, so the code check, not the policy, is the control until
  the policy change lands (exclusion from that rule plus a grant naming the edge).
- **Tampering and elevation.** The body names a reservation and states the delegation and acting
  party the edge believes in. The rail reads the tuple from its own projection and refuses unless the
  reservation is PENDING/RESERVED and delegation, grantee, debtor account (re-resolved through
  account-service), grantor ownership, amount, currency and Idempotency-Key hash all match, the last
  four under the binding row lock. A refusal is a neutral `409 RESERVATION_MISMATCH`; the differing
  field is logged, not returned.
- **Repudiation and integrity.** One payment per reservation is a schema fact
  (`uq_domestic_payments_reservation_id` plus the deferred composite binding FK), and the payment
  carries `delegationId`/`reservationId` on its created and every status-changed event.
- **Availability and eventual consistency.** A reservation the projection has not consumed yet is
  `409 RESERVATION_PROJECTION_PENDING` with `retryable: true`, never an unbound payment. While the
  projection consumer is off (`DOMESTIC_DELEGATED_SPEND_CONSUMER_ENABLED=false`, the default) every
  call answers that.
- **Authority at create time.** The route runs the ADR-0375 D1 create-time authority step on the
  bound path. The grant state and the account owner come from one lookup, before any write. A
  revoked grant, or one that does not cover the debtor account, is
  `409 DELEGATION_AUTHORITY_WITHDRAWN`, which writes no payment and leaves the reservation PENDING.
  A retry of a payment already BOUND to the reservation, under the same idempotency key, skips
  this step and takes the fingerprint-checked replay: revocation refuses the next debit, never
  the report of one that already committed. A new key against a BOUND reservation is still decided.
  A lookup outage is a retryable `503`, never a refusal.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-13 — The delegated debit re-asks its authority at create time (ADR-0375 D1)

`createDelegatedPayment` now reads account-service's
`GET /api/v1/accounts/{accountId}/delegation/authority-facts` (existing action `account.read`,
existing `openbank-services` bearer, no new identity and no new OPA action) and decides with the
pure kernel `DelegatedDebitAuthority`. The capability asked for is `ACCOUNT_INITIATE_PAYMENT`,
supplied as an argument.

**Boundary change, and the hole it closes.** Authority for a delegated debit was established once,
at reserve time, by `SpendReservationService.evaluateLockedGrant` under a row lock. Nothing
re-established it afterwards: `DelegationService.revoke` emits `DelegationRevoked` and releases no
reservation (there is no revoke-to-release wiring anywhere in the fleet), and `SpendReservation`
carries no TTL, so a `RESERVED` row persists until confirmed or released. The reserve-to-create
window was therefore **unbounded**, and a grant revoked inside it left a reservation that still
bought the payment.

- **Elevation of privilege:** a delegate whose grant has been revoked, suspended, expired,
  renounced, or narrowed to exclude the payment capability is now refused at create time, before
  any payment row or outbox message is written. Previously the only thing standing between a
  withdrawn grant and a live debit was whether anyone had released the reservation, which nothing
  does automatically.
- **Spoofing:** both lookup arguments come from the durable reservation snapshot, not the request,
  so a caller cannot select the account whose grants are consulted or the party they are consulted
  for. A test pins this with a command that deliberately names a different account and actor.
- **Denial of service:** the new call is on the delegated create path only (owner-funded payments
  do not touch it, and the shared helper decides the OWNER case before it looks at the lookup at
  all). An unreachable account-service yields `AccountAuthorityUnavailable` — the existing retryable
  503 semantic — never a refusal. This asymmetry is the control: refusing on an outage would be
  indistinguishable to the customer, to support and in the audit trail from a revoked mandate, and
  `DelegationAuthorityClient` is written so that no transport failure, HTTP status (404 included) or
  malformed grant can become an empty list.
- **Repudiation:** the refusal carries the reason code from the kernel
  (`AUTHORITY_NO_GRANT`), and an allowed delegated debit's evidence names the grant
  (`grant_id`, `grantor_party_id`) that permitted it — a grant is revocable, so nothing after the
  fact can reconstruct which one was live when the money moved.
- **Information disclosure:** no new data crosses the boundary beyond grant and party UUIDs the
  rail already handles; nothing new is persisted or logged. The facts endpoint answers only about
  the (account, party) pair the rail already holds.
- **Tampering:** none. The read is advisory-free — it can only refuse or hold, never widen.

**Residual risk.** The check is a point-in-time read before the write; a revocation landing between
the read and the commit is not caught, which is the same bound the existing ownership proof carries.
It is also the delegated path only — the owner-funded path is unaffected by design.

Tests: `DelegatedDomesticPaymentServiceTest` — revoked grant refused, capability narrowed refused,
read capabilities not accepted for a debit, unavailable holds rather than refuses, and the lookup
arguments taken from the snapshot and not the command. Falsified: removing the step fails all five;
making unavailable read as a refusal fails exactly the one written for it.
Rollback: revert the commit; no migration, no config, no new identity.

## 2026-11-18 — Czech account validity and canonical IBAN construction (#16748)

**Change.** On the owner create request, the delegated create request and business batch draft
items, creditor and debtor coordinates were checked for presence and length only. An account no
Czech bank can issue (one that fails the ČNB Decree 169/2011 mod-11 check, such as
`1234567890/0800`) was accepted and carried to the scheme. The service also had three private IBAN
builders, and none of them checked mod-11:

- `SchemeGatewayAdapter.bbanToIban` fed the raw `prefix-base` string into its own mod-97 routine.
  For a prefixed account such as `19-2000145399`, the `-` became a negative "digit", and the
  `BigInteger` parse threw `NumberFormatException`. It did not produce a wrong IBAN. The activity
  caught it as an ambiguous dispatch after claiming the dispatch marker, so the payment was held in
  `VALIDATED` for good. A base longer than ten digits overflowed the BBAN.
- `SettlementAdapter.toCzIban` (the in-house payee lookup) and `PaymentConfirmationMapper.toCzIban`
  (the settled-payment confirmation) dropped the `-` and padded the digits into the 16-digit account
  part. That put the prefix into the base slot: `19-19/0800` became an IBAN for account `1919`,
  which is a different account. So the payee lookup asked about the wrong account, and the
  confirmation named an account the payer never used.

All three now go through one builder, `CzechDomesticIban`. It checks the shape, runs mod-11 on
prefix and base (`openbank-libs-domain` `CzechAccountNumber.isValid`), lays the BBAN out as
`bankCode(4)+prefix(6)+base(10)`, and builds the IBAN with the kernel `IbanCheckDigits.build`.
That is the one ISO 7064 implementation, and it validates its result. The bank code is checked for
four-digit shape only, because no registry of assigned ČNB codes exists here.

One normalisation, `CzechDomesticIban.canonical`, serves the scheme, settlement and confirmation
paths. It accepts the split form (`prefix-base`) or a stored CZ IBAN. For the IBAN form, it slices
the BBAN into bank code, prefix and base and runs the same mod-11 check, because mod-97 alone does
not prove the account is issuable.

- **Tampering / integrity:** a mis-built IBAN names the wrong account, and nothing notices because
  the IBAN itself passes mod-97. When the coordinates denote no issuable account, the scheme adapter
  sends nothing. It returns the ISO reason the scheme would give (`AC01` IncorrectAccountNumber),
  marked `transmitted = false`. The payment ends terminally `REJECTED` / `INVALID_ACCOUNT_NUMBER`,
  and its audit detail reads "rejected before transmission". The scheme-dispatch marker the
  activity claims before calling the adapter is cleared again, so `scheme_dispatched_at` never
  claims a dispatch that did not happen. It is neither held as an ambiguous
  dispatch nor re-driven forever. The settlement lookup skips such a creditor (since 2026-12-19 it books nothing; see #19345 below).
  The confirmation shows `number/bankCode` as entered instead of making up an IBAN.
- **Spoofing / input validation:** an invalid account gets a 400 `VALIDATION_ERROR` naming the field
  at the REST edge, before the Idempotency-Key is bound or anything persists.
- **Denial of service:** none new; the check is pure arithmetic on ≤20 digits.
- **Information disclosure:** the error names the field and bank code, never the account number.

**Existing data and rollout.** The rule deliberately has no exemption for accounts issued before
the generator enforced mod-11. Such an account gets a 400 on every domestic payment it originates
and a terminal AC01 when it is the counterparty. So before this rule is enabled in an environment,
any account-service account whose own number fails mod-11 must be closed or re-issued. Count them
by reading `accounts.account_number` as the 24-character CZ IBAN, taking characters 9–14 as the
prefix and 15–24 as the base, and applying the decree weights to each. The count must be 0 among
non-closed accounts. Only the sandbox environment exists today, and the count must reach 0 again
before rollout to any other environment.

**Residual risk.** A payment already stored with a mod-11-invalid account is now rejected terminally
before transmission, which is the intended fail-closed outcome. An unassigned but well-formed bank
code still passes: the scheme answers it (`RC01`, which maps to `INVALID_BANK_CODE`).

Tests:
- `CzechDomesticIbanTest`: base and prefix mod-11 failures are rejected and valid neighbours are accepted.
- `SchemeGatewayAdapterTest`: the prefix is kept; a mod-11 failure or an 11-digit base gets AC01
  with `transmitted = false` and no client call.
- `DomesticPaymentActivitiesImplTest`: AC01 leads to REJECTED with "rejected before transmission".
- `SettlementAdapterTest`: `19-19` keeps its prefix, and a mod-11 creditor is not looked up.
- `PaymentConfirmationMapperTest`: `19-19` keeps its prefix.
- `DomesticPaymentDtosTest` and `BusinessPaymentBatchDraftValidationTest`: invalid accounts are refused.
- `DomesticPaymentMoneyBoundaryIT`: an HTTP POST with an invalid account gets a 400 naming the
  field, and nothing persists.

Each of these fails against the code before it. One exception: `bbanToIban embeds bank codes` is a
regression guard with a fixture update, not a new negative.
Rollback: revert the commit; no migration, no config.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.


## 2026-12-10 — ADR-0355 candidate worker recovery

A Ready candidate pod with no server-side workflow or activity poller is unavailable for payment execution. A reviewed pod-template recovery annotation creates a replacement candidate process with the same immutable image digest and build identity. It changes no selector, endpoint, credential, network edge, schema, routing, dispatch or API Rollout state, and leaves the legacy worker untouched. Acceptance requires both candidate pollers before any separately authorized ramp; otherwise routing remains unchanged. Residual risk: the SDK reconnect root cause remains unconfirmed, so replacement is bounded recovery rather than a claimed permanent reconnect fix.

## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For domestic-payment this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied payment-rail references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-13 — Available balance before releasing an AML hold (ADR-0374, #15999)

**Trust boundary and information disclosure.** After a case clears a held payment and the rail
re-evaluates its admission controls, domestic-payment reads the debtor account through
`GET /api/v1/accounts/{accountId}/balance`. The client sends its existing OIDC client-credentials
bearer and account-service authorizes the operation with `account.read`. The account identifier
comes from the persisted payment. The rail uses the returned account identifier, currency and
available amount exclusively for the release decision. A failed lookup logs the exception class.

**Integrity and availability.** A balance is usable only when the response identifies the debtor
account and the payment currency and supplies an available amount. Insufficient funds rejects
before scheme submission. A missing, mismatched or unavailable response keeps the payment HELD
and lets the workflow retry within the original expiry. If that expiry passes while the read is
in progress, the rail rejects the payment on expiry. The held-payment HTTP/DB tests cover enough
funds, insufficient funds, and a balance endpoint outage with recovery. The account Pact binds the
response fields the check relies on.

**Residual risk.** The balance is a point-in-time read. Another debit can consume funds between
this read and scheme submission. Binding funds across that interval requires the reservation
step in ADR-0374.

## 2026-12-17 — Retire the redundant NGINX public API ingress path

The public API host is now served only through the shared Envoy Gateway HTTPRoute; this service's NGINX Ingress and its `ingress-nginx` namespace peer in the `domestic-payment`-ingress-allow-list NetworkPolicy are removed. This narrows the trust boundary: one fewer namespace can reach the service port, and the Gateway path keeps the same TLS, authentication and OPA authorization controls, which are enforced in the service and not at the edge. No new inbound or outbound call, credential, role, topic or API listener is introduced.

Residual risk: the per-client connection cap that NGINX applied (`limit-connections`) has no Envoy Gateway equivalent, so only the per-client request rate limit remains at the edge. Rollback is a revert of the change, which restores the Ingress and the policy peer; it does not by itself restore DNS.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

## 2026-12-19 — Activity continuations stay on the safe Vert.x context (#18759)

- **Denial of service / tampering:** after a timeout or a late answer from another service, an
  admission or payment activity could resume off its Vert.x context, and the write that followed was
  refused. A control that outlived the admission budget then left the payment `RECEIVED` instead of
  `HELD`. Continuations now return to the context, so the fail-closed hold is written by that attempt.
- **Tampering:** a cancelled creditor-account lookup during settlement is rethrown. It was read as an
  unresolved account, which books the debit without crediting an in-house payee.
- Unchanged: a cancellation after the scheme call was made is still an ambiguous dispatch. The
  dispatch marker stays and the payment is not submitted again. No new caller, endpoint or privilege.

## 2026-12-19 — An in-house transfer is never booked without its payee (#19345)

- **Tampering / repudiation:** settlement read every failed payee lookup as "unresolved" and booked the
  debit alone. The payer was debited, the payee was not credited, and the payment read `SETTLED`. The
  idempotency key `domestic-settlement-<paymentId>` made that booking permanent. The lookup now answers
  found, not found (only a 404 with account-service's code `ACCOUNT_NOT_FOUND`) or unavailable (everything else). For `OWN_ACCOUNTS`
  and `INTERNAL_CLIENT`, only *found* leads to a booking request. The other answers, and coordinates that
  denote no issuable account, throw `SettlementUnavailableException` before transaction-service is called.
- **Decision:** debit-only for an unresolved payee came with #2682 as a fallback that "never blocks
  settlement". No ADR requires it. A delayed payment is visible and recoverable; a one-sided booking that
  reads `SETTLED` is neither.
- **Denial of service:** an account-service outage now delays in-house settlement. The settlement activity
  retries for 7 days, at most 5 minutes apart. `openbank_payment_unsettled_total` counts the refusals as
  `payee-lookup-unavailable` and `payee-unresolved`, and `DomesticPaymentBookingUnsettled` pages after 1h.
- **Tampering / denial of service:** a customer can enter an unknown own-bank account with a valid checksum.
  Found only at settlement, it would leave a booking clock that nothing closes and a critical alert that
  fires or is silenced, hiding later unbooked debits. `submitScheme` therefore asks for the payee first. If
  account-service does not hold the account, or on coordinates that denote no issuable account, it rejects the payment with
  `INVALID_ACCOUNT_NUMBER`: nothing is submitted, no dispatch marker is claimed, no clock opens, and the
  customer is told as for any invalid account number. A payment that already carries the marker may have
  been sent and is never rejected by this check.
- **Tampering (race):** a reset or second run can work on the same payment. The rejection commits only while
  the dispatch marker is null, decided under the row lock, and the dispatch claim requires `VALIDATED`. So a
  claimed payment is not rejected as unsent, and a rejected one is not sent.
- **Outage:** no answer is never a rejection. The payment goes on to the scheme and settlement refuses to
  book until the payee is known. Failing the activity instead would strand it: `submitScheme` gets three
  attempts within seconds and nothing re-drives a `VALIDATED` payment.
- **Information disclosure:** the rejection tells the payer that the account number was not accepted, so a
  payment can probe whether an own-bank number exists. It takes an authenticated, screened payment each
  time, and the reason and detail are those already used for an invalid account number.
- **Residual risk:** an account that disappears between the two lookups, or that could not be looked up the
  first time and turns out not to exist, is refused at settlement. The payment stays `SENT_TO_CLEARING` until
  an operator rejects it, and its booking clock stays open after that, because this rail has no waiver.
  Nothing is held for it meanwhile, so the payer can spend the money and a later booking can fail on cover.
  After 7 days the workflow fails and needs the reset in runbook 0032.
- **Spoofing / denial of service:** a 404 from a wrong route, a gateway or an ownership refusal must not reject
  valid payments. Without the code `ACCOUNT_NOT_FOUND` it counts as no answer.
- **Residual risk:** this client has no consumer contract of its own for the IBAN lookup, so no contract test
  guards that route or the code. If account-service changed the code, nothing would be rejected before
  submission, and an unknown payee would be held at settlement as `payee-lookup-unavailable`.
- **Residual risk:** the lookup used to say only that an account exists. Since #19363 the same lookup reads
  `standing.mayCredit`. An in-house payee with `mayCredit: false` is rejected before submission with
  `BENEFICIARY_ACCOUNT_CLOSED` (`AC04`). A missing `mayCredit` is not a refusal. If the account becomes
  uncreditable only after the scheme accepted the payment, settlement treats transaction-service's
  `TARGET_ACCOUNT_NOT_CREDITABLE` as terminal and rejects the payment instead of retrying for seven days.
  Scheme reconciliation of that already-accepted payment stays an operator action.
- **Residual risk:** an operator's rejection does not cancel a booking in flight, so money can move on a
  `REJECTED` payment. Pods of the older version book debit-only until the rollout is complete. Runbook 0032
  has the second check for the first case and a read-only query for the second.
- A payment already booked one-sided under its key is not repaired: if it is presented again, the replayed
  transaction no longer matches the request and is refused as a mismatch.
- Unchanged: external transfers, the classification lookups, and the debtor checks that use the same lookup.
  No new caller, endpoint, credential or privilege.

Tests: `DomesticTransactionClientWorkerThreadIT` drives the real account-service and transaction-service
clients through 401, 429, 500, 503, malformed answers, a dropped connection, a timeout, 404 and recovery.
`SettlementAdapterTest` covers both in-house scopes and the counted outcomes. `SubmitSchemePayeeCheckTest`
covers the check before submission, and `PaymentAdmissionJourneyIT` reads its columns from the real database.
`DomesticBookingClockIT` runs the claim and the rejection in both orders against the real database.

## 2026-12-24 — An unreadable stored payment is a server error (#20422)

A stored value the service cannot read (an unknown reject reason, for example) used to answer 400 with
the exception text, so the caller was blamed and could read the stored value. Reads now answer 500 with
a fixed message and a trace id. The payment id and the stored value go to the log only.

- **Repudiation / tampering:** the list fails as a whole and never leaves a payment out, so a row changed
  outside the service is noticed.
- **Denial of service (residual):** one unreadable row still blocks every list page that contains it until
  the stored value is corrected. The causes are a direct database write and version skew: an older
  version reading a value that a newer one wrote. No API request can cause it.

No new caller, endpoint, credential, or privilege. Rollback: revert the exception.

## 2026-12-22 — MCP payment-confirmation URL opens a platform ingress peer

`mcp-service` now declares `QUARKUS_REST_CLIENT_DOMESTIC_PAYMENT_SERVICE_URL` as
`https://domestic-payment.payments.svc:8443` and names the `domestic-payment-authority`
TLS bucket. The client presents `mcp-service-internal-tls`, already mounted for the
product-catalog hop, and trusts the fleet CA. The derived `domestic-payment-ingress-allow-list`
therefore admits the `platform` namespace on 8443, not on the HTTP port 8116. A client
certificate authenticates the transport only: domestic-payment still requires the bearer,
and it grants `service-account-openbank-mcp` nothing. `get_payment_confirmation` stays
refused at the MCP gate because no charter holds `query.payment_confirmation.readonly`.
No new role, endpoint, or write path. Rollback: revert the URL, the TLS bucket and the
env name, then regenerate the NetworkPolicy.

## 2026-12-22 — Operator reject or cancel refuses a claimed scheme dispatch

An operator reject or cancel used the plain status update, which ignores `scheme_dispatched_at`.
Before the scheme accepts, the status endpoint now ends a payment only through `endIfUndispatched`,
the same row-lock check the automatic rejection uses. While the marker is set and the payment is
not yet `SENT_TO_CLEARING`, the change is refused, because the payment may already have been sent.
`SENT_TO_CLEARING` means the scheme accepted the payment; the payee-unresolved rejection in runbook
0032 still lands, and the marker stays set. No new caller, endpoint, credential, or privilege.
Rollback: revert the status-endpoint write.

## 2026-12-24 — Debtor standing is checked before submission

`submitScheme` reads `standing.mayDebit` of the debtor account right before the dispatch claim, whether or not
the admission chain is on. It uses the port, the rule and the reject reason of the chain's standing step, so the
two cannot decide differently about one state of the account.

- **Tampering / elevation of privilege:** a payment goes to the scheme only after an explicit `mayDebit: true`.
  The answer is read at submission, so it also covers a change during a hold or a re-drive.
- **Denial of service:** no usable answer never sends the payment. The activity asks again after about 1 and
  7 minutes without occupying a worker, then rejects the payment as `TECHNICAL_ERROR`. Its ten minutes also run
  while no worker is there. An attempt that starts late shortens the next delay, or rejects at once if no time is
  left for another attempt, so a worker that was away for some minutes does not leave the payment `VALIDATED`.
  If no worker runs again before the ten minutes end, or one dies during the last attempt, the run fails. A sweep
  then rejects the payment, but only if it carries no dispatch claim, decided under the row lock. A claimed payment
  may have been sent and is left for reconciliation. Alerts cover missing answers, abandoned payments and payments
  that stay `VALIDATED`.
- **Information disclosure (tipping-off):** the reject reason follows from the step at which the run ended. No notice is
  sent for `SANCTIONS_HIT`, `AML_HOLD` or `FRAUD_SUSPECTED`, or if the step does not establish the reason; staff are
  alerted instead. The scheme code `RR04` maps to `AML_HOLD`. The notice text and the customer's read of a payment
  follow from one mapping, and the customer edge does not read `rejectDetail`.
- **Repudiation:** otherwise the owner is told of the rejection even if account-service could not name the owner at
  that time. A separate run retries the notice for 7 days. It holds the payment id only.
- **Spoofing:** an answer about another account id counts as no answer. A 404 counts as an unknown account, and so
  as a refusal, only with account-service's own code; any other 404 is no answer.
- **Information disclosure:** the customer reads `DECLINED` and "we could not complete it". The reason
  account-service gives is not stored, logged by this check, put in an event or used as a metric label.
- **Repudiation / double effect:** the rejection is written under the row lock and is refused once a dispatch was
  claimed. A claimed payment is neither checked nor refused, because it may already have been sent.
- **Residual risk:** an account that changes between the answer and the dispatch claim is not seen here. The
  booking has its own account checks in transaction-service.
- An account that a service debits, such as the pension payout account, has to be `ACTIVE` and unrestricted.
- No new caller, endpoint, credential or privilege: the account read, its network path and its grant are the ones
  the in-house payee check and the owner lookup already use.

Tests: `DebtorStandingBeforeSubmissionTest` (including the real workflow), `AccountStandingMappingTest`, and
`PaymentAdmissionJourneyIT` on committed rows. Rollback: the previous image.

## 2026-12-27 — A held payment names its creator (#15724, ADR-0374)

- **Spoofing:** the payment stores the login account that created it and the person behind it. Both come from the
  verified token; no request field or header names them. An ambiguous person claim counts as none.
- **Tampering:** both values are written once, with the payment, and no update changes them.
- **Elevation of privilege:** `PAYMENT_HELD` carries both, so that the case service can keep the creator out of the
  decision on the hold. A payment without a stored creator is reported as `unknown`.
- **Information disclosure:** the event gains an account name and a person id. The topic, its readers and their grants
  stay the same. audit-service keeps the whole event for the retention period of its log. The payment API does not
  return the two values.
- No new caller, endpoint or privilege.

Tests: `PaymentInitiatorsTest`, `DomesticPaymentMapperTest`, `PaymentHeldEventEvidenceTest`, and
`PaymentHoldAmlJourneyIT` on the stored event. Rollback: the previous image; the two nullable columns can stay.

## 2026-12-27 — Payment limits are reserved before submission (#15724, ADR-0374)

- **Elevation of privilege:** a session that can pay could so far pay out the whole balance. With the switch on, a
  payment over the debtor account's per-payment or daily limit is rejected before it is sent.
- **Spoofing:** the reservation calls use this service's own machine identity, not the shared one. account-service
  admits only the payment rails.
- **Tampering:** the payment id is the key, so a retry cannot take the limit twice. Whether a transfer is between one
  customer's own accounts, and so not limited, is derived by the service and never read from the request.
- **Denial of service:** no answer means the payment is not sent. It is tried again and then rejected.
- **Double effect:** the amount is released only after a stored rejection of a payment that was never sent or that the
  scheme refused. An unclear outcome keeps it reserved.
- **Residual risk:** a failed release leaves the amount used for that day. It is logged and counted.

Tests: `PaymentLimitBeforeSubmissionTest`, `DomesticPaymentServiceTest`, `AccountStandingPactConsumerTest` with the
provider replay in account-service. Rollback: turn the switch off; no data changes.

## 2027-01-01 — Screening evidence of the admission chain (#15724, ADR-0374)

Applies to the admission chain, which is off by default (`openbank.domestic.admission.enabled`).

- **Tampering:** each evaluation of a payment asks sanctions-service under request keys of its own, so its result
  comes from the lists as they are then. The keys are derived from the Temporal run and activity id, so a retried
  attempt of an evaluation repeats them and creates no second screening. A screening that is 24 hours old does not
  decide a payment: the name is screened again, once per 24 hours of the evaluation. An answer that does not say
  when it was made gives the step no result.
- **Elevation of privilege:** the case shows every list entry that matched, and the evidence fingerprint covers all
  of them. A decision covers exactly the entries the case was shown, in any order. When the entries cannot all be
  shown, the step has no result: the payment stays HELD and no decision covers it.
- **Information disclosure:** `PAYMENT_HELD` carries the list, entry id, name and score of each matched entry. It
  does not carry the debtor or creditor name. The topic, its readers and their grants stay the same, and the payment
  API returns none of it.
- **Residual risk:** a list change within 24 hours is not seen by a repeated attempt of the same evaluation.
- No new caller, endpoint, credential or privilege.

Tests: `AdmissionScreeningTest`, `ScreeningAgeTest`, `DomesticAdmissionChainTest`, `SanctionsScreeningAdapterTest`. Rollback: the
previous image.

## 2027-01-01 — The payment row says that admission decides (#15724, ADR-0374)

- **Elevation of privilege:** a payment created while the chain is on carries `admission_required`. The
  status endpoint, the re-drive and the steps outside the chain follow the row, not the switch of the pod
  they run on. Only the chain sets `admitted_at`, and such a payment is sent only with it.
  The one step outside the chain that still ends such a payment is the abandoned-submission sweep: it rejects a
  `VALIDATED` payment that was never sent and whose run failed.
- **Tampering / race:** a write that ends a hold proves under the row lock that the case request, the review
  and the decision are still the ones it evaluated.
- **Rollout:** the switch goes on only when no pod of an earlier image runs.
- **Rollback:** the switch off, then the previous image once no payment with `admission_required` is
  `RECEIVED` or `HELD`.


## 2026-12-30 — Independent review of staff instructions and pending status changes (#20857, ADR-0224)

**Trust boundary.** A staff operator or an MCP client may prepare a draft. The console sends the staff token
to the service. Each route retains its native role gate and authorization action. The service owns the maker,
the immutable instruction binding, and the final checker comparison. The operator session authority can
narrow access. The service does not trust an actor, role, signer or caller-supplied exemption.

- **Spoofing and elevation.** `POST /api/v1/domestic-payments/operator-proposals` creates a short-lived approval under
  `operator.domestic-payment.create`. Both the maker and checker must present a verified human staff token,
  a second factor and one verified person claim. The checker reads the reference at `GET /api/v1/domestic-payments/operator-proposals/{id}`.
  A second account for the same person cannot inspect or decide. Confirming a maker draft does not count
  as a second person's vote.
- **Tampering and replay.** For `POST /api/v1/domestic-payments/operator-proposals/{id}/decision` the checker independently
  supplies the full instruction from an original business record. A service-computed canonical fingerprint
  binds the rail and every typed field. Only a matching live proposal permits an atomic pending-to-terminal
  decision. The generic approval handler rejects the isolated operator action. Neither this proposal nor
  its approval ID authorizes the ordinary create API.
- **Payment release.** A positive disposition waits for a separate, single-use transaction signature.
  This surface has no route to sign, debit, book, dispatch or retry execution. A generic step-up or payee
  verification cannot authorize a transfer. Every disposition returns `released=false`.
- **Ordinary status changes.** `GET` and `PATCH` under `/approvals/{id}/review` cover
  `domestic-payment.transitionStatus` alone. A human independent of the maker rechecks the exact stored
  action, creation time, request fingerprint and complete evidence. Missing, stale, redacted, wrong-rail
  or already decided records are refused. Recording a vote leaves the original transition with the maker.
- **Disclosure and denial of service.** Account and beneficiary fields stay out of the approval summary.
  Treat the order digest and staff identifiers as sensitive. The checker must review the original instruction
  on a trusted channel. The store caps pending work per maker and action and applies a 15-minute expiry.
  A timed-out request may still have parked a proposal. Reconcile against the service before another attempt.

- Domestic Postgres stores the verified maker person in a nullable column on the approval row (V29).
  Old rows lack this field. Person-bound decisions refuse them. New decisions compare the stored identity
  inside the locked status transition. Deploy the nullable column first. Drain live proposals and approvals
  before rolling back writers and leave the column installed. The approval retention window also bounds
  retention of this new staff identifier.

Evidence is in `OperatorPaymentSupportTest` and this service's `OperatorPaymentResourceTest`.
Use `DurableApprovalStoreIT` to check the persistent identity comparison across staff logins.
