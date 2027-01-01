# Threat model — `openbank-lending-service`

> Scope: the lending/credit bounded context (origination, servicing, collateral, IFRS 9 provisioning)
> introduced in [ADR-0028](../adr/0028-lending-bounded-context.md). Money-path service per
> `openbank-libs/governance/rules.yaml: money_path_services`; this document is the ADR-0030 D2
> mandatory threat model. It records the trust boundaries, the controls already in place, and the
> maturity gaps tracked as roadmap — it deliberately does not enumerate exploitable specifics.

## 1. Assets

| Asset | Why it matters |
|---|---|
| Loan book (application, loan, schedule, stage) | Customer financial data (GDPR); the source of AnaCredit / FINREP / IFRS 9 returns. |
| Cash events posted to the ledger | Real money movement (disbursement, repayment split, write-off). Integrity here is the money-path invariant. |
| Credit decisions (maker / checker) | Governed origination (EBA/GL/2020/06); a forged or single-actor approval is a control failure. |
| Collateral register & valuations | Drives LGD / haircut and capital; tampering (or a fabricated declared value / haircut) understates risk and, since Phase 3 increment 2, is **wired into** the ECL calc via `Ifrs9.collateralAdjustedLgd` — a bad registration would directly and immediately reduce the reported ECL. **Closed (issue #621):** registration is now four-eyes / maker-checker, same shape as origination — a registered item is `PENDING` and excluded from the LGD adjustment until a DIFFERENT principal approves it (see §7). |
| Risk parameters (PD / LGD / bureau data) | Inputs to ECL; manipulation distorts impairment and capital. **Currently flat, conservative placeholder constants (`ConservativeRiskParameterSource`), not a calibrated risk model — see 06 — Compliance for the explicit non-production caveat.** The collateral-adjusted effective LGD (Phase 3 increment 2) is *derived* from these same constants plus the collateral register — a bad collateral entry does not invent a new attack surface on PD/LGD itself, but it does change what "distorts impairment" means: `haircutAdjustedCollateralValue` is now a second untrusted-input path into the LGD term, not just `lgd` itself. |
| IFRS 9 provisioning history (`loan_provisioning`) | Per-loan-per-period stage/ECL record; the delta baseline for the next cycle's ledger posting and (per ADR-0028) a future AnaCredit/FINREP input. Corruption or a skipped row causes silent under/over-provisioning. |
| Restructuring authority (reschedule/forgiveness, issue #667/#668) | `RescheduleLoanUseCase` can discard a loan's remaining unpaid schedule and grant partial debt forgiveness — a genuine credit-loss event. Single-actor (`ROLE_CREDIT_RISK`/`ROLE_COMPLIANCE`/`ROLE_ADMIN`, JWT-subject captured server-side), same authority shape as `WriteOffLoanUseCase`; a compromised or over-privileged credit-risk identity could forgive principal without a second approver. Bounded by role-gating and the existing money-path audit trail (`loan.rescheduled` outbox event); no domain-level four-eyes check today (see §5). |

## 2. Trust boundaries

1. **Client → service (REST).** Authenticated callers (officers, risk, compliance, admin) over the
   gateway. All endpoints are role-gated (D5); no `@PermitAll`.
2. **Service → ledger-service (synchronous REST).** The loan book never owns balances; it posts
   double-entry journals to `ledger-service` (`POST /api/v1/journals`, `ROLE_OPERATOR`) authenticated by
   client-credentials, behind a `LedgerCallGuard` resilience boundary. This is the money-path crossing.
3. **Service → event stream (transactional outbox).** Loan state changes flow to the analytics/downstream
   plane through the outbox (ADR-0003) — one local transaction, single extraction path, no second read
   path into the lending DB. The versioned `loan.exposure_fact` envelope (#9890) carries
   the loan, application and party identifiers, native amounts, recorded status and effective
   time. The same lending topic ACL controls producer access. Repayment and final-state facts
   commit with their local source changes. The cash confirmation fact follows the posted loan
   journal and a Transaction acknowledgement in status `COMPLETED`. Same-key acknowledgements
   use the same status check. Lending commits the fact with the existing disbursement event.
4. **Service → credit bureau / risk-parameter / valuation feeds (ports).** `@Default` no-op today; real
   integrations land later as build-time-gated `@Alternative` adapters — each a future trust boundary.
5. **Service → its own Postgres schema.** Intra-service tables only; no cross-schema reads.
6. **Service → in-namespace Redis (four-eyes `ApprovalStore`).** The ADR-0155 `RedisApprovalStore`
   (openbank-libs-runtime) is backed by a same-namespace `redis` Deployment/Service (`redis.yaml`,
   issue #1354). Ephemeral by design (persistence disabled) — a restart clears in-flight pending
   approvals, matching the TTL-bounded residual-risk posture in §7. Reachable only from
   `lending-service` (generated NetworkPolicy `redis-ingress-allow-list`, ADR-0081). Holds
   short-lived `PendingApproval` records only — no loan, balance or PII data.
7. **Service → account-service (synchronous REST, new — #3931).** `AccountServiceClient` resolves a
   party's own CURRENT account by id (`GET /api/v1/accounts/iban/{iban}` shape via
   `getByIban`) for the disbursement's customer-facing leg — see item 8 for why this exists and
   §3's new control block for why it cannot mispay. Client-credentials (`openbank-services`,
   `ROLE_OPERATOR`, accepted by account-service's `account.read`); read-only, no mutation.
8. **Service → transaction-service (synchronous REST, new — #3931).** `BorrowerCreditClient` posts
   `type=CREDIT`/`DEBIT` (no rail) to `POST /api/v1/transactions` — the disbursement's second,
   customer-facing booking. The loan book's own ledger journal (item 2 above) only ever touches
   internal GL accounts (Loans Receivable, Funding Clearing); it does **not**, and structurally
   cannot, move a customer's balance. Without this crossing a disbursed loan books an asset for the
   bank and pays the customer nothing — the defect this PR fixes, confirmed live before the fix (44
   active loans, 6.6M CZK principal, none of it reaching an account). Client-credentials
   (`ROLE_OPERATOR`, accepted by `transaction.create`). Build-time gated by
   `lending.borrower-credit.backend=rest` (§3), same pattern as item 2's `lending.ledger.backend`.
   Both are BUILD-time properties whose shipped value is the `%prod` default in `application.yaml`;
   the `LENDING_*_BACKEND` env vars cannot change them in a built image (#6057, §3). The same is
   true of `OPENBANK_TEMPORAL_ENABLED` and the origination-timer adapter (#6085, §3).
9. **Service → product-catalog (synchronous REST, new — #668).** `ProductCatalogLoanClient` reads one
   exact `/api/v2/products/{offeringId}` published revision over OIDC client credentials. It never
   writes catalog state. The adapter accepts only the banking loan schema, a matching offering id,
   canonical decimal amounts/rates, and a 64-hex content hash; malformed, unavailable, draft or
   mismatched data fails the application request closed rather than falling back to caller pricing.

## 3. Controls in place (this slice)

- **Authn/z.** Every endpoint `@RolesAllowed` with the appropriate role; sensitive reads (loan,
  schedule, arrears, impairment) gated to lending/risk/compliance/audit and audit-logged.
- **Server-side acting principal.** The acting principal for every state-changing endpoint
  (apply, decide, disburse, write-off) is the authenticated JWT subject via `actor()` — **never** a
  client-supplied field. (Write-off was hardened to this in PR #158.)
- **Four-eyes (maker-checker).** A credit decision must be made by a principal *different* from the
  application maker; disbursement by a principal different from the approver; a registered collateral
  item by a principal different from its registrant (issue #621, see §7). Enforced server-side in the
  application state machine, not a UI nicety.
- **Money-path integrity.** Postings are double-entry via the pure, unit-tested `LendingJournalFactory`
  (balanced legs asserted per `PostingKind`); the loan book mutates no balances itself.
- **Idempotent posting.** A deterministic `idempotencyKey` / `transactionId` (`UUID.nameUUIDFromBytes`)
  makes at-least-once delivery safe — a replay posts the same journal id and the ledger dedupes.
- **State-transition guards.** Write-off refuses a non-ACTIVE or fully-repaid loan; disbursement requires
  an APPROVED application. Illegal transitions return 409, not a silent mutation.
- **Offline-buildable defaults.** No-op `@Default` ports mean the service boots with zero external
  dependency; real integrations are explicit build-time opt-ins.
- **Catalog-originated loan terms (#668, new).** When an application specifies a catalog offering,
  `LendingService` resolves the published immutable revision and derives rate, tenor, currency and
  amortization constraints from it. It persists offering id, revision id, schema version and content
  hash on the application; subsequent catalog edits cannot reprice the already-originated decision.
  A catalog response that is unavailable, malformed, non-published or outside supported limits fails
  closed before application persistence.
- **Secrets.** No hardcoded credentials; config values are env-var placeholders.
- **Provisioning cycle integrity (ADR-0028 Phase 3, new this slice).** The scheduled IFRS 9 provisioning
  pass (`ProvisioningCycleScheduler` → `LendingService.runProvisioningCycle`) is a system-actor process,
  not user-triggered — there is no REST endpoint that lets a caller invoke it or supply its inputs. Its
  three specific risks and the mitigation each gets:
  - **Under-provisioning via wrong stage bucketing.** Stage 2/3 boundaries (30/90 DPD) are the pure,
    unit-tested `Ifrs9.stage`/`Delinquency.isDefaulted` primitives — the same math `GET
    .../provisioning` already exposes for inspection — not re-derived ad hoc in the scheduler. Boundary
    cases (exactly 30, exactly 90 DPD) are explicitly unit-tested.
  - **Double-provisioning via a missed delta calculation.** The cycle always posts `newEcl − priorEcl`
    (`postProvisioningDelta`), never the full ECL, and `(loanId, period)` is `UNIQUE` in `loan_provisioning`
    — a re-run for an already-provisioned period is a verified no-op (`findByLoanAndPeriod` short-circuits
    before any read of risk parameters or any ledger call), not merely "unlikely to happen twice."
  - **Wrong-direction journal.** `LendingJournalFactory.buildProvisioningLines` is unit-tested for both
    signs explicitly (increase: DEBIT expense / CREDIT allowance; decrease: reversed) and asserts the
    loan principal GL (Loans Receivable) is never touched by a provisioning entry.
  - **Batch completeness:** `findUnprovisioned` drains successive batches of every nonterminal exposure,
    including defaulted loans. Daily immutable keys support current-date completeness checks; the
    scheduler records workflow success only after the missing-eligible count is zero.
  - **Residual date-rollover recovery risk:** a process failure can interrupt a date before all
    eligible loans receive rows. The next daily tick uses a new date; `snapshotFor` reads mutable
    current loan, installment, collateral and risk state, so calling it with yesterday's `asOf`
    cannot reconstruct yesterday's ECL. Do not backdate those current inputs or treat today's
    successful pass as proof that the prior date was complete. Historical-input-backed recovery
    or a controlled accounting reconciliation remains necessary.
  - **Crash and concurrency integrity:** provisioning and terminal transitions lock and refresh the loan.
    Snapshot/state changes and frozen allowance commands commit in one database transaction. The
    outbox retries the same amount, accounting date and ledger idempotency reference; provisioning
    evidence is published only after ledger acknowledgement. Pending/failed commands suppress UI ratios.
    This is eventual accounting consistency, not a distributed transaction with the ledger.
- **Disbursement customer-credit correctness (#3931, new this slice).** The new §2 items 7-8
  crossing carries its own specific risks and mitigations:
  - **Paying nobody.** Fixed by this PR — see item 8. Verified against a real customer: a
    150,000 CZK loan disbursed 2026-05-20 whose account held only the (unrelated) welcome bonus,
    nothing from the loan.
  - **Paying the wrong account.** `AccountServiceClient.findCurrentAccount` filters on
    `accountType == CURRENT && status == ACTIVE && currency == <loan currency>` — a party with no
    such account resolves to `null`, not a guess.
  - **Silently succeeding without paying.** Either the lookup returning no account, or the credit
    call itself failing, surfaces as a **failed disbursement** — the `loan.disbursed` outbox event
    (and everything downstream: statements, notifications) does not fire. The loan's origination
    state was already claimed `DISBURSED` by the point this crossing runs; a failure past that
    point still needs operator attention, because the remote calls sit outside the booking
    transaction by design (a database transaction must not wait on another service).
  - **A half-booked loan (#11626, fixed 2026-09-30).** Before the fix the local half of a booking
    was three transactions — the `loan` row and its schedule, then the `DISBURSED` claim on the
    application, then the transition evidence — measured as three distinct `xmin` values for one
    request. A crash between them left a loan with a schedule that no claim and no event
    referenced, and two concurrent disbursements could both book a loan before one lost the claim.
    `LoanApplicationRepository.withLocked` now locks the application row and every local write
    joins that one transaction, so the loser of a race rolls its loan back instead of orphaning
    it. `LendingOutboxWriteIT` asserts the four rows share one `xmin` and is red against the old
    code (`expected "813" but was "815"`).
  - **Paying twice on retry.** `idempotencyKey = "loan:<id>:disbursement-credit"` is deterministic
    per loan — a retried disbursement call replays the same credit rather than paying again, the
    same shape the ledger crossing (item 2) already uses.
  - **Shipping built but inert.** *Corrected 2026-08-20 (#6057): the mitigation this bullet used to
    describe did not work.* `lending.borrower-credit.backend` and `lending.ledger.backend` are
    `@IfBuildProperty` gates — resolved during augmentation and frozen into the image, with ArC
    removing the losing bean's class outright. Setting `LENDING_BORROWER_CREDIT_BACKEND=rest` /
    `LENDING_LEDGER_BACKEND=rest` "in gitops", as container env, therefore changed nothing, and
    `lending.borrower-credit.backend` was not present in `application.yaml` at all, so the gate saw
    a missing property and disabled the real clients in every image ever built. Verified on the
    running pod by grepping ArC's generated bytecode: `RestLedgerPostingAdapter` 0 occurrences,
    `NoOpLedgerPostingPort` 4; `BorrowerCreditClient` 0, `NoOpBorrowerCreditPort` 4 — with
    `LENDING_LEDGER_BACKEND=rest` in that same pod's environment. `JpaLoanEventEmitter` 4 /
    `LoggingLoanEventEmitter` 0 was the control that showed the probe could tell the two apart, and
    it was bound only because its `application.yaml` default already was the production value.
    The mitigation now has three parts, none of which relies on an env var doing something it
    cannot: the shipped selection is a `%prod` default in `application.yaml` (the profile
    `quarkusBuild` augments with); the `@Default` no-ops **refuse** every call with a dedicated
    exception type instead of returning the real adapter's success value; and
    `LendingAdapterBindingVerifier` (`@Startup`, so it runs at boot rather than lazily on first use)
    compares the runtime selection against the implementation ArC actually bound and **refuses to
    boot** on a mismatch. Covered by `LedgerAdapterBindingIT` / `InertLedgerAdapterBindingIT`, which
    re-augment under both selections, and by `LendingAdapterBindingVerifierTest`.

    *Extended 2026-08-21 (#6085): the same mechanism, third property, same service.*
    `openbank.temporal.enabled` gates `TemporalOriginationWorkflowAdapter` the same way, and the
    Rollout activated it the same impossible way. Re-measured independently on the running pod:
    `TemporalOriginationWorkflowAdapter` **0** occurrences in ArC's generated bytecode,
    `NoOpOriginationWorkflowPort` **4**, with `OPENBANK_TEMPORAL_ENABLED=true` in that pod's
    environment and the `JpaLoanEventEmitter` 4 / `LoggingLoanEventEmitter` 0 control behaving as
    expected in the same probe. **Consequence: no origination durable timer — document SLA, offer
    expiry, or consumer-credit reflection/cooling-off wait — has ever been armed in this
    environment.** The bound no-op logged at `debug` and returned `Uni<Unit>`, the Temporal
    adapter's exact success value, so nothing disagreed. Two details make this a distinct entry
    rather than a footnote to the above. First, the *worker* half is not build-time gated
    (switched by `openbank.lending.worker.enabled`; named `lending.origination.worker.enabled`
    at the time of the incident), so the deployed pod registered the timers worker and
    polled the task queue normally the whole time — every observable that a reviewer would reach
    for (worker started, queue exists, pollers healthy, no errors) was green, and the client that
    starts a workflow was simply not in the image. Second, the no-op here reports a distinct
    **outcome** (`TimerArmingOutcome.NOT_ARMED_NO_WORKFLOW_BACKEND`) rather than refusing: arming
    a timer accompanies a state transition instead of being it, so a refusal would take the whole
    origination path down in an offline build — trading a missing control for an outage of the
    path the control protects. `LendingService` is the consumer that reads the outcome and warns;
    a distinct value nothing reads would be a latent trap, not a control. Covered by
    `OriginationWorkflowAdapterBindingIT` / `InertOriginationWorkflowAdapterBindingIT`, which boot
    the application with the adapter genuinely bound — the first thing in this repo to do so —
    and by `LendingAdapterBindingVerifierTest`.
- **Collateral-adjusted LGD correctness (ADR-0028 Phase 3 increment 2, new this slice).** The pure
  `Ifrs9.collateralAdjustedLgd` function and its call site in `LendingService.applyCollateral` carry
  their own specific risks and mitigations:
  - **Negative LGD from over-collateralization.** The function is unit-tested to floor the result at
    zero when haircut-adjusted collateral cover exceeds EAD — a negative LGD has no economic meaning and
    would invert the ECL sign; `collateralAdjustedLgd` clamps to `[0, lgd]` (`coerceIn`), never returning
    a value outside that range regardless of input magnitude.
  - **Regression for the existing (uncollateralized) loan book.** `applyCollateral` short-circuits on
    `registered.isEmpty()` and returns the risk-parameter source's `EclInputs` unchanged — a loan with no
    collateral registered is byte-identical to pre-increment behavior; covered explicitly by a
    no-regression unit test, not merely an absence of a new test failure.
  - **A currency mismatch silently corrupting the sum.** `applyCollateral` filters registered collateral
    to items whose `marketValue.currency` matches the loan's exposure currency before summing — a
    mis-registered collateral item in a different currency is excluded from the cover calculation rather
    than throwing (the loan book is single-currency per ADR-0028 D3, so this is a defensive filter against
    a data-entry error, not an expected path) or, worse, silently mixing currency amounts in the sum.
  - **Closed (issue #621) — collateral registration is now four-eyes-gated.** `POST .../collateral`
    (`lending.collateralRegister`) creates a `Collateral` in `PENDING` status; `applyCollateral` only
    sums `APPROVED` items into the LGD adjustment. A different principal must decide it via `POST
    /api/v1/lending/collateral/{id}/decision` (`lending.collateralDecide`) before it can reduce a loan's
    reported ECL — mirrors the `lending.approve`/`decide` origination control (§7 for the STRIDE
    supplement; this is the domain-level gate, independent of `authz.four-eyes.enforce`).
  - **Roadmap gap, not yet mitigated — no staleness bound on collateral valuation.** `marketValue` is
    whatever was declared (or externally revalued, if `CollateralValuationPort`'s no-op default is ever
    replaced) at registration time; there is no re-validation, expiry, or staleness flag, so an LGD
    reduction can be based on an arbitrarily old valuation. See the ADR-0028 delivery note's explicit
    "no real-time revaluation" caveat.

## 4. STRIDE summary

| Category | Posture | Notes / roadmap |
|---|---|---|
| **Spoofing** | Mitigated | JWT-subject identity end-to-end; client-credentials to ledger. |
| **Tampering** | Mitigated (in-flight), maturing (at-rest) | Double-entry + idempotency on the money-path; DB-level integrity & immutable audit of impairment movements tracked as roadmap. |
| **Tampering** (replay-key reuse, #10916) | Mitigated | The `Idempotency-Key` / `X-Request-ID` on both application-submit endpoints is bound to a request fingerprint (method + path + canonical body); the key is claimed atomically in Redis (`reserve`) before the use case runs; the same key with a different body is refused 409 `IDEMPOTENCY_KEY_REUSED`, a concurrent duplicate 409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`, and a refused/failed submit releases the claim. Once the use case has returned 201 the claim is never released: if storing the response then fails, the 201 is still answered and the in-flight marker is left to expire (300 s), so a retry in that window gets 409 IN_PROGRESS instead of creating a second application (#10958 review). Redis-only: no DB-level check, and pre-fingerprint records replay unchecked for one 300 s TTL. |
| **Repudiation** | Mitigated | Maker/checker identities and sensitive reads audit-logged; write-off attribution now server-derived. |
| **Information disclosure** | Mitigated | Role-gated GDPR-class reads; analytics only via the outbox stream. |
| **Denial of service** | Partially mitigated | `LedgerCallGuard` (`@Retry`/`@Timeout`/`@CircuitBreaker`) bounds ledger calls; per-tenant rate limiting is a gateway-layer roadmap item. |
| **Elevation of privilege** | Mitigated | No `@PermitAll`; least-privilege roles per endpoint; four-eyes prevents single-actor origination, disbursement, and (issue #621) collateral registration from reducing reported ECL. Origination decision states are left only through a decision: the generic `advance` does not apply to `FOUR_EYES` (409 `FOUR_EYES_DECISION_REQUIRED`), and the state machine's standard policy itself requires a four-eyes decision by a principal other than the proposer on `FOUR_EYES -> OFFERED/DECLINED`. Every post-decision state fails closed without a recorded decider (409 `FOUR_EYES_DECISION_MISSING` on advance and disburse), the disburser must differ from both proposer and approver, and refused commands are recorded as `credit.application.transition.refused` outbox evidence. |

## 5. Maturity / roadmap (tracked, not yet built)

- **Phase 2 origination cycle** — the explicit maker→checker→disburse REST flow as a first-class state
  machine (ADR-0028 D6). Until then four-eyes is enforced at decision/disburse but the full UI cycle is
  scaffolded.
- **Risk-parameter provenance** — when the no-op PD/LGD/bureau ports are replaced by real adapters, each
  becomes a trust boundary needing its own authn, integrity and audit treatment. Until then, the
  provisioning cycle's ECL is only as good as `ConservativeRiskParameterSource`'s flat constants — a
  **model-risk gap**, not a security control gap, but load-bearing enough to call out here: do not treat
  the provisioning cycle's output as an examiner-ready capital number.
- **Model validation and operations** — the demonstration parameter source fails closed unless explicitly
  enabled. A reviewed model implementation, parameter provenance, calibration, forward-looking scenarios,
  SICR/cure methodology and accounting reconciliation remain prerequisites for production use.
  Operators must monitor and recover failed allowance commands; a committed assessment alone is not
  proof that its ledger movement has completed.
- **Impairment-movement immutability** — append-only / tamper-evident storage for IFRS 9 stage and ECL
  movements feeding FINREP F 12, to strengthen the tampering/repudiation posture at rest. `loan_provisioning`
  is insert-only from the application code today, but nothing at the DB level prevents an UPDATE/DELETE.
- **Money-path mutation testing** — pitest on the journal/amortization domain math (rules.yaml
  `money_path_depth`, currently `planned`) — should extend to `LendingJournalFactory.buildProvisioningLines`
  and the delta calculation once adopted.
- **Collateral registration four-eyes: closed at the domain level, REST-layer pause not yet enforced
  (issue #621).** `LendingService.decide()`/`applyCollateral()` always require a distinct checker before
  a `Collateral` counts toward LGD — this holds regardless of `authz.four-eyes.enforce`. What remains a
  deliberate, tracked follow-up (same as `lending.disburse` today, §7): flipping
  `authz.four-eyes.enforce=true` so the REST call itself pauses (HTTP 202 + `PendingApproval`) rather than
  the maker having to separately call the decide endpoint out-of-band. Until that flip, the maker's `POST
  .../collateral` call still returns 201 immediately (the resulting row is `PENDING` and inert for ECL
  purposes) rather than 202-pausing — a process/runbook gap, not a control gap: the data cannot reduce
  provisioning without a second approval either way.
- **No collateral valuation staleness bound.** `marketValue`/`haircut` are read as-declared at
  registration time with no expiry, re-validation, or staleness flag on the LGD reduction — see §3 and
  the ADR-0028 delivery note.
- **Haircut calibration is a placeholder, not a risk model.** Per-`CollateralType` haircuts are supplied
  by the caller at registration time (`CollateralRequest.haircut`) with no platform-enforced or
  actuarially-derived table — see the ADR-0028 delivery note's explicit non-calibration caveat.
- **Cooling-off unwind has no customer-debit leg (#3931 follow-up).** Fixing the GL account-pair
  bug in `WITHDRAWAL_UNWIND` (see change log) corrected the loan book's own double-count, but a
  statutory withdrawal still does not collect the disbursed cash back from the customer's
  account — the same missing-integration shape disbursement's credit had, on the reverse leg. Not
  yet triggered in production (0 WITHDRAWN/UNWOUND loans); tracked as a follow-up rather than
  bundled into this PR.
- **Reschedule/restructuring has no maker-checker control (issue #667/#668).** Unlike origination
  (proposer≠decider) and collateral (registrant≠decider), `RescheduleLoanUseCase.reschedule` is a
  single-actor action — the same shape as `WriteOffLoanUseCase.writeOff`, which has the same gap.
  A `ROLE_CREDIT_RISK` identity can unilaterally forgive principal and rewrite a loan's remaining
  schedule. Given `principalForgiveness` is a genuine, unbounded credit-loss event, adding a
  four-eyes decision step (mirroring the collateral `register`/`decide` split) is a tracked
  follow-up, not done in this increment — flagged honestly rather than silently accepted as
  equivalent to write-off's existing (also unaddressed) gap.

## 6. Out of scope

Infrastructure-layer controls (network egress, secret storage, runtime isolation) are covered by the
platform substrate (ADR-0027) and the unified authz layer (ADR-0034), not duplicated here.

## 7. Four-eyes approval (ADR-0155) — STRIDE supplement

`POST /applications/{id}/disburse` (`lending.disburse`) and, as of issue #621, `POST
/loans/{id}/collateral` (`lending.collateralRegister`) are the money-path/provisioning-integrity
actions wired into the shared, opt-in ADR-0155 four-eyes mechanism (rollout tracked in issue #413;
sepa-payment's `PATCH /status` was the pilot). Disbursement books the loan and moves funds
(`LedgerCallGuard` → `ledger-service`); collateral registration feeds the IFRS 9 LGD adjustment
(§1, §3) — both are framed here as actions where a single actor's data can misstate the bank's
financial position. New endpoint `PATCH /api/v1/lending/approvals/{id}` lets a DIFFERENT lending
officer decide the resulting `PendingApproval` for disbursement; the maker retries with an
`X-Approval-Id` header. **`authz.four-eyes.enforce` stays `false`** — the `ApprovalStore`/endpoint
are wired, but blocking the REST call itself (pause-and-resume) is a deliberate follow-up flip, not
bundled here (see ADR-0155).

As of issue #1354 the `RedisApprovalStore` is now backed by a real in-namespace Redis (§2 item 6);
previously the bean resolved but pointed at `redis://localhost:6379` in-pod, so flipping
`authz.four-eyes.enforce=true` would have failed every gated `lending.disburse`/
`lending.collateralRegister` call on a connection refusal — a latent fail-closed money-path outage
rather than the documented pause-and-resume. The Redis backing is a precondition for that flip; the
flip itself remains a separate deliberate step, validated against this Redis in a lower env first.

Collateral registration additionally has its **own, independent, always-on domain-level gate** that
does not depend on `authz.four-eyes.enforce` at all: `LendingService.register()` always creates a
`Collateral` in `PENDING` status, and `applyCollateral()` only ever sums `APPROVED` items. A
distinct checker decides it via `POST /api/v1/lending/collateral/{id}/decision`
(`lending.collateralDecide`), which enforces `decidedBy != registeredBy` the same way `decide()`
enforces `decidedBy != proposedBy` for origination (§3). This is deliberately a second, belt-and-braces
layer beneath the shared ADR-0155 REST-pause mechanism — even with `authz.four-eyes.enforce=false`
fleet-wide (and even if the OPA sidecar / `ApprovalStore` were entirely unavailable), a single maker
cannot make their own collateral registration count toward a loan's ECL.

Note: lending already has an *application-level* maker-checker control on the origination
decision (`lending.approve`, §3 above — decide must differ from the application's maker), and now
an equivalent one on collateral (`lending.collateralDecide` — decide must differ from the
registrant). The ADR-0155 mechanism here is a further, independent control specifically on
**disbursement** and (once flipped) the REST-pause UX for **collateral registration**: even after a
valid checker decision, the shared `ApprovalStore`/`AuthorizeInterceptor` path can additionally gate
the triggering REST call itself (currently advisory, `enforce=false`).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an authorized role decides an approval/decision | `@RolesAllowed("ROLE_LENDING_OFFICER","ROLE_ADMIN")` on the ADR-0155 decide endpoint; `@RolesAllowed("ROLE_CREDIT_RISK","ROLE_ADMIN")` on `lending.collateralDecide` + OPA `@Authorize` on both |
| **E**oP | The maker approves their own disbursement or collateral registration (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (403) when `decidedBy == makerId` for the ADR-0155 path; `LendingService.decide()` for collateral throws `IllegalStateException` (409, "Four-eyes violation") when `decidedBy == registeredBy` — enforced in the domain layer itself, not just the REST layer, for both |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different disbursement | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding. Collateral's own decide endpoint has an analogous one-time-use guard: `LendingService.decide()` rejects a collateral not currently `PENDING` (409, "not awaiting a decision") |
| **R**epudiation | No record of who approved a gated disbursement or collateral registration | `PendingApproval.decidedBy`/`decidedAt` (Redis, TTL-bounded — see Residual risks below); `Collateral.decidedBy`/`decidedAt` (Postgres, permanent — no staleness/TTL concern for this path) |
| **I**nfo disclosure | Approval id enumeration reveals loan/action metadata to an unauthorized caller | `decide` requires the caller to already hold a valid, role-gated session; the ADR-0155 approval id is a random UUID (`RedisApprovalStore`, not sequential); the collateral id is the `CollateralId` already returned to the (authorized) registrant |
| **D**oS | Flooding the gated endpoints to exhaust Redis with pending approvals, or the DB with PENDING collateral rows | Bounded by the same rate-limit controls as the gated endpoint itself; each ADR-0155 `PendingApproval` is TTL-bounded (86400s); a PENDING `Collateral` row has no TTL but is bounded by ordinary row-count/rate limits, same as any other write |

**DFD update:** adds `Lending officer (checker) → PATCH /api/v1/lending/approvals/{id} → Redis
(approval:*)` alongside the existing `POST /applications/{id}/disburse` edge (the maker's retry
reuses the existing DFD edge); adds `Credit-risk officer (checker) → POST
/api/v1/lending/collateral/{id}/decision → Postgres (collateral.status)` alongside the existing
`POST /loans/{id}/collateral` edge.
**Risk class:** integrity (segregation of duties: disbursement, collateral registration) +
confidentiality (approval record scope).
**Rollback:** `authz.four-eyes.enforce=false` (default) — the ADR-0155 endpoint/store exist but do
not change any existing request's outcome until explicitly flipped. The collateral domain-level
gate (`PENDING` until decided) is NOT behind this flag and has no rollback toggle short of
reverting the commit — see the ADR-0028 delivery note and §8.

**Residual risk:** four-eyes `PendingApproval` records are TTL-bounded (Redis), not a permanent
audit trail (ADR-0155) — a durable-audit requirement for "who approved what, forever" would need
an additional store; not implemented in this PR. (The collateral decision itself, unlike the
ADR-0155 `PendingApproval` wrapper, IS durably recorded in Postgres via `Collateral.decidedBy`/
`decidedAt` — this residual risk is scoped to the Redis-backed ADR-0155 layer only.)

## 8. Compliance pack activation (ADR-0212) — STRIDE supplement

`POST /api/v1/lending/compliance-packs/proposals` + `/proposals/{id}/decide` put the legal rule
set of every origination under a runtime four-eyes gate: a compliance maker proposes a pack, a
DIFFERENT compliance principal activates it. The pack the origination guard (fail-closed,
ADR-0212 D2, behind `lending.compliance.enforce-pack`) refuses or accepts loans by is therefore
not a deployable artifact a single developer or a CI job can change — it is data that requires
two authenticated principals to alter.

| Threat | Mitigation |
|---|---|
| Tampering — one actor weakens a jurisdiction's rules (affordability floor, cooling-off, termination caps) | MakerChecker four-eyes in code (maker ≠ checker, `MakerCheckerViolation`); activated versions immutable (re-activation refused); strict closed-schema parser + ~15 compile-time invariants reject malformed or unlawful packs before any human sees them |
| Information disclosure — pack contents leak | Packs are reference data, not secrets; read endpoints role-gated (`ROLE_COMPLIANCE`/`ROLE_CREDIT_RISK`/`ROLE_LENDING_OFFICER`) |
| Repudiation — "who activated this rule set?" | Durable Postgres record per activation (`compliance_pack_activation`: maker, checker, reason, timestamps) + canonical SHA-256 `content_hash` pinned into the audit evidence (ADR-0214); unlike the Redis-backed ADR-0155 layer this trail is permanent |
| DoS — boot bricked by a corrupt activation row | Deliberate fail-loud: boot refuses to start over a corrupt activation rather than originate unprotected; operator remediation is to fix the row (the in-memory registry cannot silently run with a partial rule set) |
| Elevation of privilege — maker self-approves | Server-side identity from the JWT subject (never request body); segregation enforced twice: `Proposal.approve` and registry re-assertion |
| Tampering — two decisions arriving together are BOTH applied, and a rejected pack is enforced anyway (#3467) | The decision is a conditional UPDATE (`... where id = :id and state = PROPOSED`), so exactly one of any number of concurrent deciders claims the row and the rest are refused. Previously `decide()` tested the state against a snapshot read in a separate transaction and then wrote unconditionally, so two decisions both passed; worse, the approve leg called `registry.activate` whether or not its write survived, leaving a REJECTED row beside a pod enforcing the pack that rejection refused — and `CompliancePackRegistry` has no de-activation path (ADR-0212 D3), so that pod enforced it until restart. `CompliancePackConcurrentDecideIT` measures the race over real HTTP; on the previous code it observed both decisions accepted in 10 of 12 rounds |

**Residual risk:** pack enforcement ships behind the bootstrap flag (default `false`) until the
CZ reference pack is seeded and activated — the guard cannot protect origination while off.
Tracked as the named bootstrap follow-up (ADR-0212 D4).

**Residual risk (concurrency):** the conditional UPDATE makes the *decision* atomic; it does not
make the in-memory registry shared. A pack approved on one replica still reaches its siblings only
by the convergence path, so the at-most-once guarantee here is about the durable decision, not about
every pod agreeing at the same instant (#3467, and see the replica-convergence work tracked there).

## 8a. Czech consumer credit policy revisions (issue #8896)

The risk console submits complete policy bundles to Lending through the existing session relay.
Only `ROLE_CREDIT_RISK` with a verified interactive staff JWT can read pending versions or write
proposals and decisions. Lending records the token subject as the actor. Database constraints
reject a checker equal to the maker and prevent two approvals with the same version or effective
day. Each decision locks its proposal and checks the prior state. The database permits only the
transition from a proposed row to a terminal decision and preserves the payload, SHA-256 digest,
actors, timestamps and reason. The UI presents the exact proposed rules before deciding. A receipt
bound to the staff subject, idempotency key and request fingerprint commits with each mutation.
A concurrent or interrupted retry can recover the original response from the same evidence.

Approval schedules a future revision for Czech consumer credit. PostgreSQL checks its Prague
business day at commit so a delay acquiring locks cannot backdate approval. Origination still
applies compliance pack checks and requires adverse bureau, DSTI and DTI evidence. Earlier dates resolve
to the revision that was effective then. Storage or evaluation errors propagate to the existing
assessment failure path. Proposal text is for rule and decision rationale only.

## 9. Customer self-service origination intake (ADR-0211) — STRIDE supplement

`CustomerIntakeResource` (`POST /api/v1/lending/intake/applications`) is the first path by which a
request originating **outside the bank's staff** reaches the loan book. Until it existed, every
origination entry point was a desk endpoint, and the whole §4 posture assumed an authenticated
employee behind every write. That assumption no longer holds, so this supplement states what does.

**What it is not.** It is the MAKER leg only. The created application enters the ordinary
origination graph and still requires a human checker (`lending.approve`, four-eyes) before a
disbursement moves any money. A customer cannot originate cash by calling this endpoint, and the
§7 controls are untouched.

**Why `@RolesAllowed` cannot be the control here.** customer-edge's M2M identity carries
`ROLE_OPERATOR` and nothing else, and `AuthorizeInterceptor` classifies a client_credentials JWT as
`HUMAN` — so neither the JAX-RS role gate nor the lending rego extension (whose
`operator-lending-write` rule admits any `lending.*` action for `ROLE_OPERATOR`) can distinguish the
edge from a real person at a desk. The control is therefore a named-principal check in the handler
against `lending.intake.caller-principal`, which refuses every call when unset.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | An operator (or any `ROLE_OPERATOR` holder) files an application in a customer's name | Handler compares `SecurityIdentity.principal.name` to `lending.intake.caller-principal` and refuses on mismatch; an unset value refuses everything rather than admitting any operator. Covered by `CustomerIntakeResourceTest` (the test suite goes red when the check is removed). |
| **S**poofing | A customer applies on behalf of another party | The party id comes only from `X-Customer-Party-Id`, which customer-edge derives from the customer JWT's `party_id`/`sub`; the request body has no party field at all, and the nil UUID is refused. |
| **T**ampering | An applicant prices their own loan, or picks the compliance regime that judges them | `nominalAnnualRate`, `jurisdiction`, `productType` and `currency` are server configuration, absent from the request schema. An unpriced product refuses (403) rather than defaulting a rate. |
| **T**ampering | An applicant bypasses the ADR-0212 pack guard by declaring a jurisdiction with no active pack | Same as above — jurisdiction is not caller-supplied, so the (jurisdiction, productType) key the guard resolves is fixed by configuration. |
| **R**epudiation | "Did the customer really ask for this?" | The maker is recorded as `customer:<partyId>`, namespaced so it can never be mistaken for a desk principal in the ADR-0214 evidence trail nor satisfy a checker leg; customer-edge emits `LOAN_APPLICATION_SUBMITTED` to the audit stream with the upstream status. |
| **D**oS | An app floods intake, filling the application table and the operator queue | Bounded by customer-edge's `RateLimitFilter` on the customer-facing side and by the amount/term bounds here; the feature defaults OFF (`lending.intake.enabled=false`), so the exposure exists only once deliberately enabled. Per-party application-rate limiting is a gap — see below. |
| **E**oP | Self-service intake becomes a route to disbursement | It is not: intake creates an application, never a `Loan`; `lending.disburse` remains a separate four-eyes desk action. |

**Residual risks / gaps (not closed by this change):**

- **No per-party intake rate limit in lending-service.** The only throttle is customer-edge's
  generic filter. A compromised edge, or a second future caller, could enqueue applications faster
  than the desk can dispose of them. Bounded in practice by the feature defaulting off.
- **No SCA on submission.** ADR-0211 puts SCA on the *signature*, not the application, so this is
  by design — but it means an attacker holding a live customer session can file an application in
  that customer's name. The consequence is an entry in the operator queue, not money movement.
- **The rego rule is documentation, not enforcement.** `edge-customer-intake` names the intended
  caller, but `operator-lending-write` already grants the same action more broadly; the rule only
  becomes load-bearing if that blanket operator grant is narrowed.

## 9a. Customer credit journey read and indicative quotes (ADR-0269) — STRIDE supplement

Two new inbound surfaces on the same customer-edge trust boundary as section 9, and both are read
paths, which changes what can go wrong: section 9's risk is a fraudulent WRITE, these risk a
DISCLOSURE and a MIS-DISCLOSURE.

- `CustomerCreditJourneyResource` — `GET /api/v1/lending/intake/applications[/{id}]`. Returns the
  caller's own applications as customer-readable journeys.
- `CustomerQuoteResource` — `POST /api/v1/lending/intake/quotes`. Returns an indicative,
  non-binding price. Persists nothing.

Both reuse section 9's caller control verbatim: the handler compares `SecurityIdentity.principal.name`
to `lending.intake.caller-principal` and refuses when it does not match or is unset. On the quote
route the party is the `CustomerContext.scope` result of the `X-Customer-Party-Id` header, so a
customer-acting caller that omits the header is refused rather than priced; the journey read still
takes the party from that header directly.

| Threat | Scenario | Mitigation |
|---|---|---|
| **I**nformation disclosure | An operator, or the edge with a forged header, reads another customer's credit history | Rows are filtered by the header party id; a foreign application id is answered **404, not 403**, so a not-found and a not-yours are indistinguishable and the id space does not leak. Covered by `CustomerCreditJourneyResourceTest`. |
| **I**nformation disclosure | The journey leaks the bank's internal assessment | The projection exposes canonical states, step codes and the decision engine's machine-readable reason codes only. A human checker's free-text `decisionReason` is deliberately NOT exposed, and a reason code is dropped on any non-refused state. |
| **T**ampering | A caller prices their own loan by supplying a rate | The quote body carries only amount and term. Rate, currency, bounds and product all come from `CustomerIntakeConfig`; an unconfigured rate refuses the call rather than quoting zero interest. |
| **R**epudiation / mis-disclosure | The customer is shown an instalment or APRC that the contract later contradicts | The instalment comes from the shared `Amortization` schedule the loan would actually be booked against, and the APRC from `Aprc`, the single implementation permitted to compute it (ADR-0269 rule 4). No client, campaign template or model may compute either. |
| **I**nformation disclosure | A customer in financial distress is handed a tailored instalment | The ADR-0269 rule-2 distress floor gates pricing as well as offers: a suppressed quote is a **409 with a reason code and no price fields**, never a 200 with empty numbers (which a client renders as "0"). |
| **D**oS | An app floods the quote endpoint | Pricing is pure computation with no persistence and no upstream call beyond the eligibility read; throttling is customer-edge's `RateLimitFilter`, as in section 9. The same per-party gap noted there applies. |
| **E**oP | A quote becomes a commitment | Structurally prevented: `CustomerQuote` has no id and no accept path, and the wire DTO carries `binding: false` explicitly. A binding offer is a separate object from the decision engine and does not exist yet (#6214 follow-on). |

**Deliberate asymmetry worth recording:** the quote endpoint does NOT require `credit_offers`
consent, while the pre-approved read will. ADR-0269's rule is that the bank must not *initiate*;
refusing to answer a price question the customer just asked would be the same dark pattern pointing
the other way. The distress floor applies to both, because there the answer itself is the harm.

## 9b. The credit-offer gate's own dependencies (ADR-0269 #6215) — STRIDE supplement

The gate that decides whether a customer may be offered or quoted credit now reaches two services
outbound: consent-service for `CREDIT_OFFERS`, and analytics-sink for the 360 credit profile
(`gold_party_credit_profile`). Both are new outbound client edges from a money-path service.

| Threat | Scenario | Mitigation |
|---|---|---|
| **T**ampering / **E**oP | A compromised or misconfigured upstream answers "consent granted" or "healthy cash flow" for everyone | Neither answer can *grant* anything on its own: consent only unlocks the PUSH surface, and the profile only relaxes thresholds the hard-fact rules (arrears, hardship) apply independently from lending's own book. A single upstream cannot manufacture an offer. |
| **D**oS / availability | consent-service or analytics-sink is slow or down | Both reads fail CLOSED with a 2s timeout: an unreadable consent yields `SIGNALS_UNAVAILABLE`, an unreadable profile yields `complete = false` and a refusal. The cost of an outage is a suppressed offer, never an unconsented or unassessed one. |
| **I**nformation disclosure | The credit profile leaks another party's finances into a decision | The profile is fetched by party id on an internal, OIDC-authenticated route restricted to operator/auditor/admin roles; the party id comes from the same trusted header the rest of section 9 uses, never from a request body. |
| **R**epudiation | The bank cannot show what a creditworthiness decision was based on | The profile is a query over the ADR-0023 tamper-evident bronze layer, so the inputs can be recomputed as at a date; `monthsObserved` records how much history actually existed. |
| **S**poofing | An unauthenticated caller reads a customer's cash-flow profile from analytics-sink | The route is `@RolesAllowed(OPERATOR, AUDITOR, ADMIN)`; the party id is parsed as a UUID *before* interpolation, which is also the injection boundary — ClickHouse's HTTP interface has no bound-parameter path. |

**Known gap, stated rather than modelled away:** enforcement orders and insolvency proceedings have
no source in this deployment — no service ingests a court register. The decision still treats them
as non-suppressing, because a permanent `complete = false` would refuse every offer forever and be
indistinguishable from the feature being switched off. What changed (#6646) is that the *state* is
no longer indistinguishable from a clean answer: see section 9d. This remains the first thing an
operational-risk review of this gate should challenge.

## 9c. Customer financial health (ADR-0269 rule 5) — STRIDE supplement

`GET /api/v1/lending/intake/financial-health` — a third read on the section 9 trust boundary, with
the same caller and party-header controls. It composes the ADR-0269 credit profile with the loan
book, so it concentrates in one response things that until now lived in separate services.

| Threat | Scenario | Mitigation |
|---|---|---|
| **I**nformation disclosure | The route becomes a convenient summary of another customer's finances | Party comes only from the header the edge sets from the JWT; the loan read and the profile read are both scoped by it. Same 403/400 split as section 9a — an authorised caller with no scope is a bad request, not a forbidden one. |
| **I**nformation disclosure | The view leaks the bank's assessment of the customer | It carries zones and the working behind them, never a score, a rating, an eligibility or a reason code. The credit decision remains the ADR-0213 engine's and is not reachable from here. |
| **T**ampering / misleading | An unavailable upstream produces a flattering view | Every pillar can answer UNKNOWN and does so independently: a failed profile read greys out cashflow and obligations while the loan-derived pillars stand. Nothing is approximated — in particular the reserve is left UNKNOWN rather than inferred from unspent cashflow, which would show a customer a buffer they do not have. |
| **T**ampering / misleading | No live loans reads as a healthy debt ratio | An empty loan book gives debt service 0; an *unreadable* one gives null, and null makes the obligations pillar UNKNOWN. The two are not collapsed, because only one of them means "this customer has no debts". |
| **D**oS | The route fans out to two upstreams per call | Both reads are best-effort with the service's existing timeouts; a slow upstream costs a greyed-out pillar, never a hung request. |

## 9d. The court-register signal source (ADR-0269 rule 2, #6646) — STRIDE supplement

`CourtRegisterSignalSource` is declared as an outbound client edge for the INSOLVENCY and
ENFORCEMENT suppression facts. **No upstream is configured in any environment, so no traffic
crosses this boundary today** — the class exists to make the unconfigured state nameable, not to
call anything. It is modelled here because the edge is now declared in code, and because the
threat picture changes materially the day a register is procured.

The defect it closes is not an exposure but an ambiguity. Both facts were previously hardcoded
`false`, which is the identical value a genuinely consulted, empty register returns — so an empty
INSOLVENCY set read as *no customer is insolvent* rather than *we never looked*, and the gap never
reached the `complete` flag. On the two hardest facts in a hard suppression floor, the gate was
therefore fail-**open** while reading as fail-closed.

| Threat | Scenario | Mitigation |
|---|---|---|
| **T**ampering / misleading | An unconfigured feed is read as a clean register, so a customer with an insolvency marker is offered credit | `CourtRegisterSignalState` has no default: `NOT_CONFIGURED`, `CLEAR` and `MARKER_PRESENT` are distinct values and every call site must state which it means. A regression test asserts an unconfigured register is not reported as clear. |
| **R**epudiation | The bank cannot show whether a register was consulted for a given decision | `openbank_lending_court_register_feed_configured{signal}` is 0/1 per signal, and is named for whether the feed is *configured* — not for a findings count, which would need rewriting the day one is procured, and which cannot distinguish "no markers" from "no feed". |
| **D**oS / availability (future) | Once a register is procured, an outage silently reverts the gate to the current permissive behaviour | The state is explicit, so an outage maps to `NOT_CONFIGURED` rather than to `CLEAR`. Whether that should suppress is a policy decision recorded in #6646 and deliberately unchanged here; the point of this slice is that it becomes a decision rather than an accident. |
| **I**nformation disclosure (future) | Court-register queries reveal which customers the bank is assessing | No upstream exists, so nothing is disclosed today. A procured register puts customer identifiers on an external boundary and needs its own entry here before it is wired. |

**Boot-time visibility:** the bean is `@Startup`, not plain `@ApplicationScoped`. A lazy bean's
`init` gate does not run until first use, which for a rarely-exercised path can be never — the
warning that the code cannot fire would itself never fire.

## 9e. The credit-offer eligibility read surface (ADR-0269 rule 2, #8918) — STRIDE supplement

`GET /api/v1/lending/credit-offers/eligibility/{partyId}` is a NEW inbound REST surface on a
money-path service, so it is modelled here before it is wired (ADR-0030 D2).

It exposes a decision the service already made in-process. The gate calls itself the one place a
credit offer is cleared, and that was true of its intent and false of its reach: it had no wire
surface, so the only caller was `CustomerQuoteResource` asking the PULL question. Every push
surface ADR-0269 governs had no way to ask, which is why rule 2's distress floor was enforced
nowhere on that side.

The sensitivity is the point: an allowed/suppressed pair plus a reason code is a statement about a
named person's financial distress — `ARREARS`, `INSOLVENCY`, `HARDSHIP`. It is a smaller disclosure
than the underlying facts and a real one.

| Threat | Scenario | Mitigation |
|---|---|---|
| **E**levation of privilege | A backend service reaches other lending endpoints through the door opened for this read | The OPA rule `service-credit-offer-eligibility` is scoped to ONE action and one principal. Tests assert the same identity gets nothing else from it, and that the edge does not inherit it. The action is read-only and has no write counterpart to be confused with. |
| **I**nformation disclosure | A caller enumerates party ids and harvests who is in arrears | Callers are in-repo M2M on the shared `openbank-services` client, so this is every backend service at once — accepted for a single read, and the reason it is not widened. The route is not on the customer edge and no customer token reaches it. Rate limiting and per-caller identity are NOT solved here: the shared client cannot distinguish campaign-service from any other, which is a known limit of the current M2M model (ADR-0206 D5) rather than something this route introduces. |
| **S**poofing the surface | A caller asks the PULL question to skip the consent half | `OfferSurface.PUSH` is fixed in code and is not a parameter. PULL's consent exemption exists for a customer who asked; making the surface caller-supplied would hand that exemption to anyone who passed the right string. |
| **T**ampering / misleading | An unreachable gate is read as permission | The route answers a decision or an error and never "probably fine". Callers must fail closed; `SIGNALS_UNAVAILABLE` already suppresses inside the gate rather than guessing. The failure direction is stated in the OpenAPI description so a caller cannot claim it was undocumented. |
| **R**epudiation | The bank cannot show why a customer was or was not marketed to | `policyVersion` is in the response, so a decision can be tied to the decision-table version that produced it (ADR-0213). The reason code is contract, not a log line. |
| **D**oS / availability | A large campaign sweep multiplies one DB read plus one analytics profile call per party | Real and unsolved here: this slice reduces the volume by moving the check to delivery rather than enrolment, but not the unit cost. Caching would need an explicit freshness bound, because a stale "not in distress" outlives the arrears that ended it — the harmful direction. Recorded in #8918 rather than inherited by accident. |

**Update (#8918 part 2): the caller now exists.** campaign-service consumes this route before every
credit send, which turns a declared-but-unused surface into a live cross-namespace ingress edge —
`campaign` was added to this namespace's allowed ingress by `gen-network-policies.py`.

What that changes, and what it does not:

| Threat | Scenario | Mitigation |
|---|---|---|
| **I**nformation disclosure | A second namespace can now reach an endpoint that states whether a named party is in arrears | The edge is declared, generated and reviewable rather than ambient — an undeclared caller is still DROPPED by the same policy. The blast radius is unchanged in kind: the shared `openbank-services` principal already made this readable by any backend service, which is the limitation recorded above, not one this edge introduces. |
| **D**oS / availability | A campaign sweep drives call volume into lending | Reduced, not solved: the check sits at DELIVERY rather than enrolment, so the volume is what is actually being sent today rather than everyone in a segment. Unit cost (one DB read + one analytics call per party) is unchanged and is recorded in #8918. |
| **T**ampering | A lending outage is read by the caller as permission to market | campaign-service raises rather than answering "not allowed": an outage is retriable infrastructure state, never a customer-policy suppression, so nothing is sent AND nothing is recorded as a distress refusal. |

## 9e-1. Party-service's open-credit read (#15755) — STRIDE supplement

`GET /api/v1/lending/parties/{partyId}/open-credit` is a NEW inbound REST surface. Party-service asks it before a
GDPR Art. 17 erasure. It is read-only and answers one boolean: whether a loan or an application is unfinished.

| Threat | Scenario | Mitigation |
|---|---|---|
| **S**poofing / **E**levation of privilege | Another backend service uses the route, or party-service reaches other lending actions through it | OPA rule `service-party-open-credit-read` names ONE action and ONE client, party-service's own, not the shared one. A veto refuses every other principal, staff included, because broader staff rules would admit them. Tests assert it for each staff role, the edge, the shared client and the risk engine. While `AUTHZ_ENFORCE` is off for a caller, the role check on the resource is what holds. |
| **I**nformation disclosure | A caller enumerates party ids and learns who has credit | The answer carries no loan id, amount or status. The route is not on the customer edge. |
| **T**ampering / misleading | An outage or an unknown state is read as "no open credit", and the data of a borrower is erased | The route answers or fails; party-service refuses the erasure on any failure. A written-off loan still counts as open, because the claim still exists. So does a declined application whose review is pending. Reviews, applications and loans are read in the order in which credit moves, so credit that moves during the check is not missed. The answer covers one id: party-service asks for merged ids separately. |
| **R**epudiation | Nobody can show why an erasure was refused | Party-service returns every blocker to the caller and records the erasure requests it accepts. |
| **D**oS | The read loads lending | One query per erasure request, which is a rare staff action. |

**Network edge.** The generated ingress policy now admits the `party` namespace on the service ports, because
party-service's manifest declares `LENDING_SERVICE_URL`. Party-service uses the private-CA mTLS listener (8443),
which requires a client certificate, and presents its own workload certificate.

| Threat | Scenario | Mitigation |
|---|---|---|
| **S**poofing / **E**levation of privilege | Another pod in the `party` namespace opens a connection to lending | The policy admits a namespace and not a single workload, so it only decides who can connect. Every business route still needs a valid bearer token, and the policy rule above grants this read to party-service's client alone. |
| **D**oS / availability | The rule is missing in the cluster while party-service already asks | The call is dropped and the erasure is refused; nothing is erased. The rollout order therefore puts this policy before party-service. |

## 9f. The risk engine's loan-book read (ADR-0314 D4) — STRIDE supplement

`GET /api/v1/lending/loan-book?asOf=` is a NEW inbound REST surface on a money-path service,
modelled here before any deployed caller exists (ADR-0030 D2). It moves a trust boundary: a
machine can now read the WHOLE loan book in one call — every on-book loan's terms, remaining
schedule, latest IFRS 9 stage and party id (as an opaque reference) — where before the only bulk
reads were capped console views for staff.

It is READ-ONLY BY CONSTRUCTION: one `GET` (`LendingSecurityTest` asserts no write verb exists on
the resource), three repository reads, no posting, no event, no state change. Why it exists: the
risk engine must tie every loan out to the ledger's Loans Receivable, and no event carries a
loan's remaining schedule, so the engine pulls it at snapshot time.

| Threat | Scenario | Mitigation |
|---|---|---|
| **E**levation of privilege | The shared M2M identity reaches other lending actions through the door opened for this read | `@RolesAllowed` admits `ROLE_API` on this ONE endpoint only. OPA rule `service-risk-loan-book-read` is scoped to one action and one principal (`service-account-openbank-services`); rego tests assert that principal still cannot disburse, and that another `ROLE_API` service account is denied. |
| **I**nformation disclosure | The whole book, with party references, leaves lending in one response | Callers are the credit desk, admins and the shared M2M client — the last is every backend service at once (ADR-0206 D5 limit, as for 9e). The edge proxy is explicitly vetoed (`prohibited`) because base `operator-read-any` would otherwise admit its `ROLE_OPERATOR`. No name, address or national id is returned — only the party UUID. No deployed caller yet: risk-engine runs with the read switched off until lending serves an mTLS listener, so there is no network-policy edge to review today. |
| **T**ampering / misleading | A partial book is read as the whole book and the risk figures understate exposure | The book is returned whole or not at all: over 20 000 loans the call fails (`LoanBookTooLargeException`) rather than truncating. The outstanding is derived from the remaining installments, so the two cannot disagree in the response. |
| **T**ampering / misleading | A past `asOf` is read as exact | As-of reconstruction is best effort and says so in the OpenAPI description: status has no history and a reschedule replaces the unpaid tail. The consumer ties every loan out against the ledger at the same date; where the reconstruction is wrong the run is UNTIED, not silently accepted. |
| **D**oS / availability | A snapshot storm loads lending's database | Snapshots are operator-triggered and idempotent on their input; each read is three indexed queries. Not rate-limited beyond the fleet limiter — accepted for a single internal caller, revisit if the engine gains a scheduler. |
| **R**epudiation | Which book did a risk run see | The risk engine hashes this response into its run's input hash (ADR-0314 D2), so a figure is tied to the exact book read. |

## 9g. Customer-requested human review of an engine decline — STRIDE supplement

A decision-engine decline is terminal (`DECLINED`, ADR-0211 D1). The applicant can request review by a
person (`POST /api/v1/lending/intake/applications/{id}/decline-review`, customer-edge principal only) and
staff decide it (`/api/v1/lending/decline-reviews`). The request carries no customer statement and the
customer gets no reason for the outcome. The declined application never leaves its
terminal state and the shared origination graph is untouched: the review is its own record
(`loan_decline_review`), and an overturn opens a *successor* application in `FOUR_EYES`, so the
credit decision itself is still the existing four-eyes decision.

**What it is not.** It cannot approve credit. An overturn creates an application waiting for a
second, different human; no money moves and no loan exists until the existing decision and
disbursement controls (§7) are passed.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller asks for a review of someone else's decline | Customer route is the named customer-edge principal only (the §9 check); the party is `X-Customer-Party-Id`, never a body field, and the application is read filtered by owner, so a foreign id answers 404, indistinguishable from an absent one. The review replay key is bound to the resolved customer party. |
| **S**poofing | A service account decides reviews | `@RolesAllowed` is `ROLE_CREDIT_RISK`/`ROLE_ADMIN`; the actions `lending.declineReview.*` are deliberately NOT in `rules.yaml: role_action_matrix` (a matrix line is a grant to any HUMAN-typed principal, machines included), and `lending_rest_ext.rego` carries an explicit machine veto, proved by a negative OPA test. |
| **T**ampering | A decline made by a person is re-opened, or an engine decline is re-reviewed in a loop | Reviewable only when `DECLINED` with a stored engine outcome and no recorded human decider; a human decision records `decidedBy`, which ends it. One review per application (unique constraint), repeats are idempotent. |
| **T**ampering | Two reviewers decide the same review, or an overturn leaves a half-written state | The decision is one conditional UPDATE (`where status = REQUESTED`); the loser gets 409 and writes no successor or event. Claim, successor and events commit in one transaction under the application row lock. |
| **T**ampering | An overturn opens an application intake would refuse today | Before anything is written, the overturn re-runs intake's refusal gates against today — origination allowed for the product (compliance pack, when enforced), the FLOATING-rate switch, rate terms against the new first due date — and answers 409 `SUCCESSOR_NOT_ORIGINABLE`, leaving the review `REQUESTED`. The successor's first due date is recomputed with intake's own rule (`FirstDueDate`) and its compliance pack is the one active today. |
| **R**epudiation | A reviewer overturns a decline without a recorded reason | Impossible: the request type rejects a reason under 10 characters, the schema CHECK rejects a decided row without reviewer and reason, and the reviewer is the JWT subject, never client-supplied. The reason is kept on the review row and never published. |
| **R**epudiation | "What did the engine say that the reviewer saw?" | The engine's reason codes, policy versions and decision time are snapshotted on the review at request time; events carry ids and machine codes only. |
| **I**nformation disclosure | The customer reads an officer's note or the reviewer's reason | The customer DTO carries status and timestamps only; the engine's own reason codes are already on the journey projection. Events carry no free-text personal data. |
| **D**oS | Review requests flood the staff queue | Bounded by construction to one review per application and by the window (`lending.decline-review.window-days`, default 30); a request needs an engine-declined application of the caller. The edge's rate limiting sits in front. |
| **E**oP | A reviewer approves the credit they overturned | The successor's proposer is the reviewer, and the existing four-eyes `decide` refuses an approver equal to the proposer (`SEGREGATION_OF_DUTIES`). |
| **E**oP | A member of staff reviews their own decline | **Only partly mitigated.** `SELF_REVIEW` refuses a reviewer whose principal name equals the applicant's party id, and nothing more: staff principals are not party ids, and the platform has no staff-to-party identity mapping (the `party_id` claim exists only in the customers realm), so an employee reviewing their own decline is not detected. The four-eyes approval by a second person is the remaining control, and only for an overturn: a confirmed decline has one decider. |

**Residual risks / gaps:**

- **Not yet offered to a customer in the app**: customer-edge exposes the request route, and a pact
  replay on every pull request holds its path and caller. The first-party app does not show it yet.
- **The request carries no statement**: the customer can ask for a review but cannot add a point of
  view or grounds for contesting the decline through this route.
- **No staff-to-party conflict-of-interest check** (see the EoP row): needs an identity mapping the
  platform does not have. Follow-up.
- **The successor is not re-priced and not re-evaluated.** It keeps the declined application's
  nominal rate and catalog snapshot (up to the review window old), and there is no fresh engine
  evaluation: its engine fields are null and `predecessorApplicationId` names the declined row,
  which is what the four-eyes approver sees. Re-pricing needs the intake pricing path (catalog
  profile resolution, or the intake-configured rate) reachable from a non-request context; that is a
  restructuring of intake, not part of this change. Follow-up.
- **No SLA timer on a pending review**; only the successor's four-eyes wait has the 5-day escalation.

## 9h. Party arrears read for the engagement exclusion (#19255) — STRIDE supplement

`GET /api/v1/lending/parties/{partyId}/arrears` is a new inbound REST surface. Engagement calls it on lending's private-CA mTLS listener (8443, client auth required) before it clears the marketing `ARREARS` exclusion. The body is one boolean. Days past due use the Prague accounting day, the same day the provisioning cycle uses. Loan ids and amounts stay inside lending.

| Threat | Scenario | Mitigation |
|---|---|---|
| **E**levation of privilege | The shared `openbank-services` identity uses this door to reach other lending actions | OPA rule `service-party-arrears-read` is scoped to `lending.arrears.read` only. Tests deny another `ROLE_API` client and deny the same identity on `lending.list`. |
| **I**nformation disclosure | A caller learns whether a named party is past due | The route is not on the customer edge. The answer is a boolean, not the loan book. The shared client still cannot tell engagement from any other backend service; that limit is the existing M2M model, and this route does not widen it. |
| **T**ampering | An unreachable lending read is treated as a cure | Engagement clears `ARREARS` only when the read succeeds and `overdue` is false. A missing `overdue` field, a failed call, or a timeout keeps the exclusion and retries the event. |
| **S**poofing | A plaintext or undeclared caller reaches the route | The deployed URL is HTTPS on 8443. The generated lending ingress admits the `engagement` namespace on 8126 and 8443; an undeclared namespace is still dropped. |

## 9i. Exposure-quality read for FINREP F 18.00 and F 19.00 (#9888) — STRIDE supplement

`GET /api/v1/lending/reporting/exposure-quality?asOf=` is a new inbound REST surface. Finrep-service calls it on lending's private-CA mTLS listener (8443, client auth required). It returns sums by currency, stage, days past due and forbearance. A reschedule now also writes one row to `loan_forbearance_measure`; it moves no money.

| Threat | Scenario | Mitigation |
|---|---|---|
| **S**poofing / **E**levation of privilege | Another backend uses the route, or finrep reaches other lending actions through it | OPA rule `service-finrep-exposure-quality-read` names one action and one client, finrep's own. A veto refuses every other service account whatever its roles. Tests deny the shared client (also with staff roles), party-service, another `ROLE_API` client and the edge, and deny finrep every other lending action tried. |
| **I**nformation disclosure | The caller learns one borrower's state | No loan, party or contract identifier is returned. A sum over a single loan is still that loan's amount, without anything that names it. The route is not on the customer edge. |
| **T**ampering / misleading | A partial assessment is read as the whole book | The answer carries the day's provisioning-cycle status and the number of loans on the book without an assessment. Finrep turns both into data gaps and compares the sums with the ledger. |
| **T**ampering / misleading | A measure is recorded but its reschedule does not finish | The measure is written before the schedule, keyed by loan and loan version. A retry replaces its facts with its own. A reschedule that is never retried leaves the loan reported as forborne, which overstates forbearance and never hides it. |
| **R**epudiation | Nobody can show who granted a measure or when | The row holds the authenticated principal, the accounting day and the assessment that stood then. Measures from before this change are recovered from the service's own events and marked as such. |
| **D**oS | The read loads lending's database | One caller, one day of provisioning rows read through an index on the date (V42), a small aggregated answer. |
| **T**ampering / misleading | An instance older than V42 serves a reschedule during a rollout and records no measure | The report counts loans with a `loan.rescheduled` event and no measure, and finrep turns the count into a data gap. |

## 9j. Outstanding principal on the party's loan list — STRIDE supplement

`GET /api/v1/lending/loans?partyId=` now also states what is still owed on each loan. The route, its roles and its
OPA action `lending.list` are unchanged. The customer edge will subtract the figure from the customer's net worth.

| Threat | Scenario | Mitigation |
|---|---|---|
| **T**ampering / misleading | A debt that lending cannot state is read as zero, and the customer sees a net worth that is too high | The field is null, not zero, for a written-off loan and for a loan without a schedule, and the contract says null is unknown. The figure is the same sum the risk engine ties out against the ledger, not a second formula. |
| **T**ampering / misleading | A finished loan is counted as a debt from the unpaid rows left in its schedule | Closed, settled, withdrawn and unwound loans answer zero without reading the schedule. A test covers every status. |
| **I**nformation disclosure | A caller learns more about a borrower than before | Every role that can list loans can already read each loan's schedule, which gives the same figure. No new caller, role or route. |
| **D**oS | The list costs more to serve | One more query per request, for the installments of one party's loans, whatever their number. |

## 9k. Allowance-movement read for FINREP F 12.01 and F 12.02 (#9889) — STRIDE supplement

`GET /api/v1/lending/reporting/allowance-movements?from=&to=` is a new route on the surface of §9i: the same caller, listener, roles and OPA action (`lending.exposureQuality.read`), so the policy does not change. It returns sums by currency and stage. A trigger on the outbox insert also records each released allowance in `loan_allowance_release` (V46); it moves no money.

| Threat | Scenario | Mitigation |
|---|---|---|
| **S**poofing / **E**levation of privilege | Another caller uses the route | The rule and the veto of §9i decide on the action, which this route shares. The readers and the underlying records are the same, so sharing it widens nobody's access. |
| **I**nformation disclosure | The caller learns one borrower's state | No loan, party or contract identifier is returned. A sum over a single loan is still that loan's amount, without anything that names it. The route is not on the customer edge. |
| **T**ampering / misleading | A release is posted but not recorded, or the reverse | The row is written by a database trigger in the transaction that queues the posting, also for a pod of the previous version. Ended loans with an allowance and no release are counted in the answer. |
| **T**ampering / misleading | Releases from before V46 are missing | They are recovered from the events still in the outbox. Any that were purged show up in the same count. |
| **D**oS | A failure in the trigger blocks repayment or write-off | It only inserts a row it can join to an existing assessment, and ignores a repeated one. A command it cannot read rolls the whole step back before anything is committed; the service builds the command itself, and the tests drive a write-off through it. |
| **D**oS | A long period reads much of the provisioning history | One caller. Each loan is read through an index on loan and date (V46), three rows per loan. |

## 9l. AnaCredit's monthly loan-book read (#9890) — STRIDE supplement

anacredit-service reads the existing `GET /api/v1/lending/loan-book?asOf=` once a month over the private-CA listener (8443). No route, OPA rule or role is new. Each entry gains `assessmentAtAsOf`, the stage and days past due recorded for that day.

| Threat | Scenario | Mitigation |
|---|---|---|
| **S**poofing / **E**levation of privilege | A pod in the `anacredit` namespace uses other lending routes | It authenticates as the shared M2M client, which already had this read (§9f). The generated ingress also admits the namespace to the HTTP port, as for every caller; OPA decides per action on both listeners. |
| **I**nformation disclosure | One more service receives the whole book with party references | anacredit keeps amounts for legal entities only. For a household loan it stores identifiers. |
| **T**ampering / misleading | The latest stage is taken for the stage on the reference date | `assessmentAtAsOf` is null unless that day's cycle covered the loan, and anacredit then lists the loan as unresolved. |
| **D**oS | The read costs more | One more query per request, for the assessments of a single date. |

## 10. Change log

- **2027-01-01** — **AnaCredit reads the loan book (#9890).** New caller and generated ingress for the `anacredit` namespace; additive response field `assessmentAtAsOf`. No new route, OPA rule, event or migration. STRIDE is in §9l. Rollback: switch anacredit's read off, then revert the NetworkPolicy.
- **2026-12-31** — **Allowance-movement read and recorded releases (#9889).** New inbound route `GET /api/v1/lending/reporting/allowance-movements` under the existing OPA action `lending.exposureQuality.read`, table `loan_allowance_release` and its outbox trigger (V46). STRIDE is in §9k. Rollback: revert the route; the table and trigger can stay.
- **2026-12-31** — **Outstanding principal on the party's loan list.** Additive response field on `GET /api/v1/lending/loans?partyId=`; no new route, caller, role, event or migration. STRIDE is in §9j. Rollback: revert; a reader then sees the field missing and must treat the amount as unknown.
- **2026-12-26** — **Exposure-quality read and granted forbearance measures (#9888).** New inbound route `GET /api/v1/lending/reporting/exposure-quality`, OPA action `lending.exposureQuality.read` for `service-account-openbank-finrep`, generated lending ingress for the `finrep` namespace, and table `loan_forbearance_measure` (V42). STRIDE is in §9i. Rollback: switch finrep's read off, then revert the route, the rule and the NetworkPolicy; the table can stay.
- **2026-12-23** — **Party arrears read and engagement ingress (#19255).** New inbound route `GET /api/v1/lending/parties/{partyId}/arrears`, OPA action `lending.arrears.read` for `service-account-openbank-services`, and generated lending ingress for the `engagement` namespace. Engagement dials 8443 with `engagement-internal-tls`. STRIDE is in §9h. Rollback: revert the route, the rule, and the regenerated NetworkPolicy.
- **2026-12-15** — **Audit evidence mTLS NetworkPolicy alignment (#18968).** The generated audit
  ingress rule now places lending-service's existing evidence-bundle caller on audit-service 8443
  only, matching the private-CA mTLS edge already recorded below, instead of also admitting legacy
  plaintext 8113. The separately admitted ARC attestation identity can read anchors only; it is not
  a caller of lending's evidence bundle and receives no lending credential. No lending endpoint,
  bearer-forwarding rule, client certificate, role or outbound destination changes. The threat
  change is reduced transport exposure; an audit outage still fails the evidence read closed with
  no fallback to a partial local bundle.
- **2026-12-23** — **Customer quote party comes from the verified customer scope (#17843).** `POST /api/v1/lending/intake/quotes` binds `X-Customer-Party-Id` and resolves it through `CustomerContextResolver.scope` before pricing. **Spoofing:** a customer-acting edge call with a missing or malformed header is refused with 400; the nil UUID stays refused. The named customer-edge principal check is unchanged. No new endpoint, caller, privilege, event or migration. Rollback: revert.
- **2026-11-12** — **Staff decision on a decline review (#15751).** `loan_application.predecessor_application_id`
  (V34), events `credit.decline_review.confirmed|overturned`, endpoints `GET /api/v1/lending/decline-reviews`
  and `POST /api/v1/lending/decline-reviews/{id}/decision`, actions `lending.declineReview.read|decide`
  (human-only, OPA machine veto). See §9g.
- **2026-11-12** — **Customer request for human review of an engine decline (#15751).** New table
  `loan_decline_review` (V32), outbox event `credit.decline_review.requested`, endpoint
  `POST /api/v1/lending/intake/applications/{id}/decline-review` (customer-edge only, action
  `lending.intake`). See §9g.
- **2026-10-23** — **Lending is a day-close participant (ADR-0342, #13167).** New outbound edge:
  `PUT /api/v1/ledger/accounting-days/{date}/participants/lending` to ledger-service, over the same
  `ledger-service` base URL and named oidc-client `m2m` (Keycloak `openbank-lending`) as the existing
  journal POST — no new credential, client or port. The ledger authorizes it as its OWN action
  `ledger.close.participate` (rule `service-close-participation`, which binds each account to its one
  participant name), never the generic `ledger.create`. New table
  `lending_close_job_run` (V28) recording, per Prague accounting day, that the accrual and
  provisioning passes ran and what they did; a new hourly `LendingCloseParticipationScheduler`
  folds those rows into the report. **STRIDE-S:** the ledger accepts a `lending` report only from
  `service-account-openbank-lending`. **STRIDE-T/R:** the report is derived from the service's own
  persisted runs, never caller input; a due pass with no recorded run produces NO report, so a late
  or crashed pass holds the ledger's close. An accrual the ledger refuses with `409
  ACCOUNTING_DAY_CLOSED` (D4) is recorded REFUSED with that category; any other failed pass, and a
  provisioning pass that leaves exposures unprovisioned or cannot count coverage, is REFUSED with a
  fixed category, never RAN. An accrual pass the batch cap cut short (the use case reads one row
  past the batch as a probe) is REFUSED `due installment(s) left unaccrued`, so a capped pass cannot
  report a complete day. Both passes now take their as-of date from the Prague accounting day
  (`AccountingClock.bank`) once at the start and file their evidence under that same date, so a pass
  crossing midnight, or a UTC pod, cannot accrue for one day and report another. Reasons carry categories and counts only — no loan id, party id or
  exception text leaves the service. **STRIDE-D:** a ledger outage only delays the report (re-offered
  every tick, the day waits and pages). **Review hardening:** (1) provisioning's allowance journals
  are dispatched by the outbox, so the day is not reported while any `lending.allowance.posting` row
  for it (payload `accountingDate`, indexed in V28) is still PENDING/DISPATCHING/FAILED; SENT rows
  are its journals and DEAD rows (the outbox gave up, a closed-day 409 included) make the day
  REFUSED. (2) Each pass marks itself in flight before working; the day is not reported while the
  marker stands (a pass running across midnight cannot be overtaken by an earlier RAN row), and a
  marker older than the derived stale threshold (`LendingCloseJobs.staleAfter`, see (5)) is reported REFUSED `pass started and never
  completed`, so a crash cannot hold the day unresolvably. (3) The accrual drains truncated batches
  within `drain-budget` / `max-drain-rounds`, and each pass first re-drains every earlier day in the
  lookback still REFUSED as truncated, as of that day, re-recording it RAN once nothing is left. (4) A
  report the ledger receives after it TIED_OUT or LOCKED the day is stored `late = true` and never
  moves the day (`DayCloseParticipantsIT`: a later REFUSED is stored late). (5) Final review: a pass that crashed mid-way is healed — its stale in-flight marker joins the
  catch-up set, so the next pass re-runs that day and re-records it. The stale threshold is DERIVED,
  `drain-budget × (lookback + 1) + 30m`, so it can never be configured below the longest live pass, and
  the drain deadline is checked per installment inside a batch. The ledger refuses postings into a
  day past cutoff (only OPEN accepts; `409 ACCOUNTING_DAY_CLOSED` under enforce), so accrual journals
  are dated in the CURRENT Prague day: a catch-up for D books D's remainder in the open day, D's row
  records the installments covered and today's row the journals. The V28 partial index is a plain,
  boot-time CREATE INDEX (rationale and out-of-band CONCURRENTLY recipe in its header). The ledger keeps the check in `shadow`; flipping
  to enforce is an owner step. Rollback: revert the application while preserving additive V28 run
  evidence; schema removal needs a separate reviewed retention plan.
- **2026-10-14** — **Explicit origination commands: withdraw / submit-documents / sign, KYC-validity expiry, four-eyes SLA escalation** (ADR-0211 D3 slice; refs #12748). Four new endpoints: desk `POST /api/v1/lending/applications/{id}/withdraw|submit-documents|sign` under new actions `lending.withdraw` / `lending.submitDocuments` / `lending.sign` (desk-role sets in `lending_rest_ext.rego` plus the edge `prohibited` veto, 37 rego tests), and the customer edge `POST /api/v1/lending/intake/applications/{id}/withdraw` reusing the existing `lending.intake` action. **Elevation of privilege / spoofing:** the actor is the JWT subject on the desk endpoints and the vouched edge principal on intake; the intake endpoint looks the application up owner-filtered so a customer touching another party's id gets the same 404 as a missing one — existence is not disclosed across the trust boundary. **Tampering / repudiation:** `sign` persists the signature-artefact hash (V27 adds nullable `loan_application.signature_artefact_hash`, additive, rollback = `DROP COLUMN`) via a same-claim compare-and-set (`compareAndSetSignature`, mirroring `claimDecision`), so the row either carries the hash the decision claimed or the sign fails closed; the hash corroborates the signature evidence without storing the artefact itself. **Withdrawal boundary (ADR-0211, not ADR-0215):** application withdrawal is available only pre-disbursement — `SIGNED` and every terminal state refuse with 422 through the state machine, which remains the single authority on lawful transitions; the statutory post-disbursement cooling-off unwind stays a live-loan path (ADR-0215). **Four-eyes SLA:** a new `FOUR_EYES` timer branch escalates after 5 days — it emits a `credit.application.four_eyes_sla_escalation` evidence event and increments `openbank.lending.origination.four_eyes_sla_escalation`; it NEVER auto-approves (no human edge leaves the graph) and is idempotent by aggregate re-read, so replay cannot double-escalate. **KYC validity:** a new `KYC_PENDING` branch expires the application via the existing `expireIfInState` after 30 days to `EXPIRED`. Timer constants live in the workflow source because `run`/`stateEntered` signatures are frozen by in-flight histories — replay safety, not config. The state machine gained property tests (jqwik) over lawful walks and human-only edges. No new caller, topic, network-policy edge or machine privilege. Money-path: the PR needs two approvals. Rollback: revert; V27 is additive.
- **2026-10-03** — **Evidence bundle reads the audit chain; `lending_outbox` joins SENT retention** (#11900, ADR-0214 D3, ADR-0329). `GET /applications/{id}/evidence` now calls audit-service's `GET /api/v1/audit/evidence/{id}` with the caller's own bearer (`CallerTokenClientHeadersFactory`), never the m2m client: no service identity is granted the audit trail, and audit-service's rule refuses service accounts outright. **STRIDE-T/R:** the bundle is now the tamper-evident chain, each event with its recomputed hash status, instead of a mutable delivery buffer — an edited row shows as `MISMATCH`. **STRIDE-I:** the residual recorded on the entry below is closed in code: nothing reads a SENT `lending_outbox` row any more, and the repository implements `SentOutboxRetention`. The purge itself stays switched OFF (`LENDING_OUTBOX_RETENTION_ENABLED=false`) until the outbox↔chain parity check in 05-operations passes, because events sent before audit-service subscribed (2026-07-31) may exist only here. **STRIDE-D:** audit-service unreachable makes the evidence read 503 — deliberately no fallback to a partial local bundle. New egress lending→audit over audit-service's private-CA mTLS listener (8443, `audit-authority`, client identity `lending-internal-tls`) — the request carries a bearer token, so never plaintext (ASVS V9.1); NetworkPolicy regenerated.
- **2026-10-03** — **`lending_outbox` is EXEMPT from fleet SENT-row retention** (ADR-0329). Every other outbox now purges SENT rows after 7 days; this one does not, because its SENT rows are the ADR-0214 evidence bundle (`GET /applications/{id}/evidence` reads them through `findByAggregateId`) and purging them would empty that bundle. Residual risk, recorded rather than fixed here: loan-event payloads (applicant and credit data) stay in this table for the life of the database. Closing it needs the evidence moved to a store with its own retention; the exemption sits in `check-outbox-sent-retention.py` and fails CI once lending opts in.
- **2026-09-26** — **Replay key bound to a request fingerprint on `POST /api/v1/lending/applications` and `POST /api/v1/lending/intake/applications` (#10945).** **Tampering / repudiation:** previously the same `Idempotency-Key` with a DIFFERENT body replayed the first request's response, so a second, different loan application was answered as the first and silently never happened. Now the key is claimed atomically (`IdempotencyStore.reserve`) together with a SHA-256 fingerprint of method + path + the canonicalised request DTO (libs `RequestFingerprints`, #10916/#10922) before any use case runs: a mismatch is refused **409 `IDEMPOTENCY_KEY_REUSED`**, a concurrent duplicate **409 `IDEMPOTENCY_REQUEST_IN_PROGRESS`**, and a refused or failed submit releases the claim, while a submit that created the application keeps it even if storing the response fails. The binding lives only in Redis (no DB-level check). Records stored before this deploy carry no fingerprint and are treated as a match for one TTL window. No new endpoint, caller, privilege, event or migration. Rollback: revert. Intake fingerprints the customer's `CustomerIntakeRequest`, not the clock-derived application built from it.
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

- **2026-09-25** — **Transport control tightened: OIDC TLS verification is `required` outside `%dev` (#10865).** `quarkus.oidc(-client).tls.verification: none` sat at the top level of `application.yaml`, so it applied to `%prod` too; inert while the in-cluster Keycloak leg is plain http, it would have skipped certificate and hostname validation of the token issuer / JWKS the moment that leg moved to https (Spoofing of the IdP). It now lives under `"%dev":` only, and gate `oidc-tls-verification-profile-scoped` keeps it there.
- **2026-09-25** — Ledger-backfill request history for the admin console (#10618): READ-ONLY `GET /api/v1/lending/ledger-backfill/requests?limit=` (1..100) and `GET .../requests/{id}`, both on the existing action `lending.ledgerBackfill.read` (ROLE_FINANCE / ROLE_ADMIN humans; the service-account veto applies unchanged). `BackfillRequestView` additively exposes `proposedAt` / `decidedAt` / `executedAt`. **Information disclosure:** the rows carry maker/checker/executor principal names and plan hashes — already visible to the same roles through the write responses; no party data. No write path, posting, event or migration. Rollback: revert.
- **2026-09-25** — **Privilege change: ROLE_FINANCE runs the ledger backfill (#10618).** `LedgerBackfillResource` `@RolesAllowed` widens from ROLE_ADMIN to ROLE_ADMIN + ROLE_FINANCE on all four actions (`lending.ledgerBackfill.read/propose/decide/execute`). OPA: new `finance-ledger-backfill` allow reason (HUMAN, not `service-account-*`, ROLE_FINANCE, backfill actions only); the role veto becomes "neither ROLE_ADMIN nor ROLE_FINANCE", and the service-account veto is unchanged, so no machine identity can reach the flow whatever roles it holds. **Elevation of privilege / repudiation:** maker != checker stays in `LedgerBackfillService` (`MakerCheckerViolation`, 422) and the approval stays bound to the plan hash re-checked at execution; execute is granted to FINANCE as well, because the control is the two-person approval and keeping execute ADMIN-only would make a platform administrator a party to every finance posting. ROLE_FINANCE gains no other lending action (rego test `test_finance_denied_other_lending_writes`). No new endpoint, posting shape, event or migration. Money-path: two approvals. Rollback: revert; the realm role can stay unassigned.
- **2026-09-24** — New caller admitted: the `risk` namespace (openbank-risk-engine) on lending's ingress, via the regenerated NetworkPolicy. The generator admits a caller namespace on both the HTTP port (8126) and the mTLS listener (8443), as for every existing caller; risk-engine itself only dials 8443 with a client certificate from `openbank-ca`. The only operation it is authorised for is the read-only `lending.book.read` (#10729). No write path, no new endpoint. Rollback: revert; the caller side has its own switch.
- **2026-09-24** — **Trust-boundary change: the risk engine's loan-book read (ADR-0314 D4, #10618).** New READ-ONLY `GET /api/v1/lending/loan-book?asOf=` (action `lending.book.read`, `@RolesAllowed` ROLE_API / ROLE_CREDIT_RISK / ROLE_ADMIN) returning every on-book loan with its Loans Receivable GL code, rate terms, remaining installments and latest IFRS 9 stage; see section 9f. OPA: new identity-scoped `service-risk-loan-book-read` for the shared M2M account, the action added to `credit-risk-desk`, and the edge vetoed in `prohibited`. Two new repository reads (`findOnBook`, `findByLoans`); `LendingGlChart` now also exposes the Loans Receivable CODE per currency (the UUID set is derived from it, unchanged values). No write, posting, event, migration or change to any amount. No deployed caller yet (risk-engine's read is off until lending has an mTLS listener), so no network-policy edge. Money-path: the PR needs two approvals. Rollback: revert the commit.

- **2026-09-24** — Loan rate terms (ADR-0314 D5, #10618). `loan_application` and `loan` gain `rate_type` (FIXED default; every existing row is FIXED, which is true since nothing here has ever repriced), and the FLOATING terms `rate_index` (closed enum), `spread`, `reset_frequency_months` (1/3/6/12) and `next_reset_date`, under a V18 CHECK that permits exactly the two shapes. They are accepted on the existing `POST /applications` under unchanged authz, validated to 400 first, copied onto the loan at disbursement, and added to the existing `loan.disbursed` payload. No new caller, endpoint, topic or privilege. **Tampering / economic:** the schedule and every posting still use `nominalAnnualRate`; the terms change no amount. **FLOATING origination is OFF by default** (`lending.origination.floating-rate-enabled`), because no engine reprices a floating loan at its reset date yet, and a floating loan whose rate silently never moves would misstate both the customer contract and the risk engine's view. Catalog loans are FIXED-only. Rollback: revert; V18 is additive and its comment carries the down-migration.
- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or credit-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-21** — Trust-boundary change (ADR-0269 rule 5): `GET /api/v1/lending/intake/financial-health`,
  a customer-facing read that composes the credit profile with the loan book. See section 9c. No
  score and no eligibility; every pillar degrades to UNKNOWN independently, and an unreadable loan
  book is deliberately distinguished from a customer with no loans.

- **2026-08-21** — Trust-boundary change (ADR-0269 slice 3, #6215): two new outbound client edges
  from the credit-offer gate — consent-service (`CREDIT_OFFERS`) and analytics-sink (the 360 credit
  profile) — plus their `rest-client` configuration. See section 9b. Both fail closed on timeout or
  error; neither can grant an offer on its own, because the hard-fact rules read lending's own book.

- **2026-08-21** — Trust-boundary change (ADR-0269 slices 1-2): two new customer-edge-facing read
  surfaces, `GET /api/v1/lending/intake/applications[/{id}]` and `POST /api/v1/lending/intake/quotes`.
  See section 9a. Same caller and party-header controls as section 9; new risks are disclosure of
  another party's credit history (closed by owner filtering plus a 404-not-403 answer) and
  mis-disclosure of price (closed by server-only pricing through `Amortization`/`Aprc` and a
  reason-coded 409 when the distress floor suppresses).

- **2026-08-20** — Catalog-governed loan origination (#668). Adds the product-catalog OIDC read edge
  described in §2 item 9. The caller may select an offering, never a revision or a rate: the service
  validates the exact published banking-loan revision, persists its immutable identity/hash, and
  rejects currency, tenor, amortization or principal-range mismatches before creating an application.
  This closes price/configuration tampering at the money-path intake boundary; a catalog outage is a
  fail-closed validation error, never a fallback to request-supplied economics. Consumer and provider
  Pact coverage replay the full response seam. Rollback: leave `catalogOfferingId` absent and legacy
  applications preserve their existing server-side rate flow.

- **2026-08-17** — Disbursement customer-credit leg (#3931). **New trust boundaries added to §2
  (items 7-8).** The loan book's ledger journal only ever posted to internal GL accounts (Loans
  Receivable, Funding Clearing) — it recorded a bank asset and paid the customer nothing.
  Confirmed live before this fix: 44 active loans, 6.6M CZK principal, none of it ever reaching an
  account; traced one specific 150,000 CZK disbursement end to end. Adds `AccountServiceClient`
  (account-service, read-only IBAN/party lookup) and `BorrowerCreditClient` (transaction-service,
  `CREDIT`/`DEBIT`, no rail — booked same-day per the settlement-scope fix, oss#5225) as new
  outbound edges, gated by `LENDING_BORROWER_CREDIT_BACKEND=rest` (§3 new control block; §2 items
  7-8). Either step failing surfaces as a failed disbursement, not a silent one — the
  `loan.disbursed` event does not fire until the customer is actually paid. Also fixed in the same
  change: `WITHDRAWAL_UNWIND`'s ledger journal used the `DISBURSEMENT` account pair unchanged
  instead of its reverse, doubling Loans Receivable instead of clearing it on every statutory
  cooling-off withdrawal — a GL-correctness fix with no new trust boundary (0 WITHDRAWN/UNWOUND
  loans in production; caught by inspection, not by symptom). The customer-debit leg of an unwind
  remains unfixed — new roadmap item in §5. Rollback: revert the commit, or leave
  `lending.borrower-credit.backend` unset (the `@Default` no-op fails loud rather than silently
  resuming the pre-fix behavior). Note the activation described in this entry did not in fact take
  effect until #6057 — see §3 "Shipping built but inert".
- **2026-08-05** — Trust-boundary change (#3734): `operator-lending-write` now excludes `service-account-*` principals, and a new `prohibited` veto closes the eight matrix-granted lending writes (`approve`, `collateralDecide`, `collateralRegister`, `create`, `disburse`, `repay`, `reschedule`, `writeoff`) to `service-account-openbank-edge` — the role_action_matrix grants them to ROLE_OPERATOR and matrix-allows bypasses rule-level exclusions. The edge's verified customer flow, `lending.intake` (loan application, `CustomerEdgeResource.applyForLoan`), is preserved via `edge-customer-intake`; the ~12 non-matrix writes (`acceleration.execute`, `advance`, `default.mark`, `approval.decide`, ...) are closed by the exclusion alone. Ext moved from generator heredoc to standalone `lending_rest_ext.rego` with a 16-test opa suite.
- **2026-08-03** — Missing required query/header parameter answered 500, not 400 (#3104). A required `@QueryParam`/`@HeaderParam` declared with a non-nullable Kotlin type was fed `null` by JAX-RS when the caller omitted it, and answered **500** rather than 400 (#3104). Kotlin's null-safety is compile-time only, so the declared type only decided where the failure landed: a non-suspend handler threw `Intrinsics.checkNotNullParameter` at the method boundary, and a **suspend** handler got no intrinsic at all, so the null flowed into the body. `partyId` on the two list endpoints (applications, loans). These are read-only queries scoped BY that party, so a null reaching the repository is a query with no subject; the handlers are non-suspend, so in practice it threw at the boundary and 500'd first. The `@Authorize(action = "lending.list")` gate is unchanged and still runs before the guard. No new caller or boundary. Rollback: revert.
- **2026-07-31** — Termination and early-exit lifecycle (ADR-0215): termination
  sub-lifecycle states + guard, settlement quote (expired quote refused), statutory
  withdrawal with unwind journal + day interest, DPD/CRR-178 default gates, mandatory
  forbearance gate, four-eyes bank termination (CREDIT_RISK maker, COMPLIANCE checker),
  notice-period acceleration, collateral release with closure, credit.loan.transition
  evidence. V10 migration.
- **2026-07-31** — Credit evidence emission (ADR-0214): canonical
  credit.application.transition events in the transactional outbox (PII-minimised:
  ids, versions, hashes), evidence bundle endpoint GET /applications/{id}/evidence
  (ROLE_COMPLIANCE/ROLE_AUDIT), audit-service consumes openbank.lending.events.
- **2026-07-31** — Temporal durable origination timers (ADR-0211 D2): per-application
  OriginationTimersWorkflow (document SLA with half-time reminder, offer expiry,
  reflection/cooling-off wait), generation-counter invalidation, idempotent expire/advance
  activities against the aggregate, build-gated Temporal adapter with offline no-op default.
  **The build gate never selected the Temporal adapter in any shipped image; corrected 2026-08-21
  (#6085) — see §3 "Shipping built but inert". Arming these timers for the first time is a
  customer-visible behavioural change: offers begin to expire, unanswered document requests begin
  to time out, and the reflection period begins to advance on its own.**
- **2026-07-31** — Canonical origination graph wired (ADR-0211): V8/V9 status migration
  (PROPOSED→SUBMITTED, APPROVED→OFFERED, REJECTED→DECLINED), state machine guards on
  apply/decide/disburse, `POST /applications/{id}/advance`, sandbox STP flag (never prod).
- **2026-07-31** — CZ reference pack (`compliance-packs/cz-consumer-credit-v1.json`) with a
  rot-guard test + activation runbook. Enforcement flag stays `false` until the pack is
  four-eyes-activated per environment (ADR-0212 D4 bootstrap order: seed → activate → verify → flip).
- **2026-07-30** — Compliance pack four-eyes activation (ADR-0212 slice 1): `compliance_pack_activation`
  table (V7), boot rehydration of the in-memory registry, admin propose/decide endpoints, fail-closed
  origination guard behind `lending.compliance.enforce-pack` (default off — bootstrap). Threat
  supplement in §8.
- **2026-07-22** — Deploy an in-namespace Redis backing the four-eyes `ApprovalStore` (issue #1354).
  The CDI bean already resolved (ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`) @Produces `RedisApprovalStore`), so
  `AuthorizeInterceptor`'s "no store → log + proceed" branch was never taken for lending; the store
  pointed at `redis://localhost:6379` in-pod. Flipping `AUTHZ_FOUR_EYES_ENFORCE=true` would have
  failed every `lending.disburse`/`lending.collateralRegister` on a connection refusal — a latent
  fail-closed money-path outage. Adds `redis.yaml` (Deployment+Service, mirroring balances) +
  `QUARKUS_REDIS_HOSTS` env; regenerated `network-policies.yaml` (new `redis-ingress-allow-list`).
  **New trust boundary added to §2 (item 6); §7 updated.** `authz.four-eyes.enforce` stays `false`
  — enforcement flip is a separate deliberate step, validated against this Redis in a lower env
  first. No app-code or DB schema change (gitops + threat-model only). Rollback: revert the commit.
- **2026-07-22** — Multi-currency GL posting correctness (issue #1275). The loan book posts in the
  loan's own (client-supplied) currency, but the GL accounts were fixed to CZK (V19 +
  `LendingLedgerConfig.Gl` `@WithDefault` UUIDs), so the first EUR/USD/GBP disbursement would 422 at
  ledger-service (line/account currency-match check) — a money-path **availability** defect on the
  ledger crossing (§2 boundary 2), invisible to unit tests (pure factory), the outbox IT
  (dispatch-disabled) and the CZK-fixed pact. Fix: `LendingGlChart` selects the per-currency leaf set
  by loan currency and **fails loud** on an unseeded currency (no silent mis-post); ledger migration
  `V20` seeds the EUR/USD/GBP leaves; funding-clearing reuses the shared per-currency Customer Cash
  Clearing accounts. The `@WithDefault` placeholders — which let the service boot green and 422 at
  first posting rather than failing loud — are removed (accounts are now platform-fixed in code, like
  transaction-service's `PaymentJournalFactory`). No trust-boundary change; no new external surface.
  Rollback: revert the commit (safe only before a real non-CZK entry references the V20 accounts).
- **2026-07-09** — Reschedule/restructuring (ADR-0028 follow-up, issue #667/#668). New
  `RescheduleLoanUseCase` + `POST /api/v1/lending/loans/{id}/reschedule`
  (`lending.reschedule`, `ROLE_CREDIT_RISK`/`ROLE_COMPLIANCE`/`ROLE_ADMIN`). Deletes an ACTIVE
  loan's remaining UNPAID installments and replaces them with a new schedule generated from the
  outstanding balance (net of an optional `principalForgiveness`) via the same `Amortization`
  primitive origination uses; already-paid rows are never touched, and new rows continue the
  installment numbering after the last paid one so a future repayment's ledger reference can never
  collide with an already-posted one. A positive `principalForgiveness` books a new
  `RESCHEDULE_FORGIVENESS` `PostingKind` — same GL accounts as `WRITE_OFF`, kept distinct only for
  audit-trail attribution. The loan's `version` is bumped and persisted on every reschedule as the
  durable half of the forgiveness posting's idempotency key. **New asset row added to §1**
  (Restructuring authority); **new roadmap gap added to §5** (no maker-checker control, same
  unaddressed shape as `WriteOffLoanUseCase`) — flagged honestly, not closed by this change. No new
  trust boundary (same ledger/outbox crossings as write-off); no DB schema change (reuses the
  existing `installment` table). Rollback: revert the commit.
- **2026-07-09** — Collateral registration four-eyes (ADR-0028 follow-up, issue #621), closing the
  gap PR #607's threat-model update flagged. `Collateral` gains `status`
  (`PENDING`/`APPROVED`/`REJECTED`), `registeredBy`, `decidedBy`, `decidedAt` (Flyway `V5`, existing
  rows backfilled to `APPROVED`). New endpoint `POST /api/v1/lending/collateral/{id}/decision`
  (`lending.collateralDecide`, `ROLE_CREDIT_RISK`/`ROLE_ADMIN`) lets a DIFFERENT principal decide a
  `PENDING` registration; `LendingService.decide()` enforces `decidedBy != registeredBy`
  domain-side (409 on violation). `applyCollateral()` now filters to `APPROVED` only — a `PENDING`
  or `REJECTED` item cannot reduce a loan's ECL. `lending.collateralRegister` (the registration
  action's new `@Authorize` verb, replacing the previous `lending.create`) added to
  `rules.yaml: four_eyes.verbs` so the shared ADR-0155 REST-pause mechanism recognizes it the same
  way it already recognizes `lending.disburse` — `authz.four-eyes.enforce` stays `false` (unchanged
  fleet convention), so this PR does not change whether the REST call itself pauses; the
  domain-level PENDING-until-decided gate is independent of that flag and is always on. Updated §1
  (Collateral register asset), §3 (control block closed), §4 (EoP row), §5 (roadmap item
  downgraded from "no control" to "REST-pause enforcement flip still pending, domain gate closed"),
  §7 (STRIDE supplement extended to cover collateral alongside disbursement). Rollback: revert the
  commit (`V5`'s own rollback note drops the new columns/type; pre-migration behavior returns).
- **2026-07-08** — ADR-0155 four-eyes enforcement rollout (issue #413), mirroring the
  sepa-payment pilot. New endpoint `PATCH /api/v1/lending/approvals/{id}` + ApprovalConfig (since consolidated into libs-runtime `RedisApprovalStoreProducer`)
  (Redis-backed `ApprovalStore`) + `AuthorizeInterceptor` four-eyes gate on `lending.disburse`
  (openbank-libs-runtime, shared, opt-in). New STRIDE supplement §7. `authz.four-eyes.enforce`
  defaults `false` — no behavior change to any existing request in this PR; flipping it is a
  tracked follow-up. No DB schema change (Redis, TTL-bounded); rollback = revert the commit (or
  leave `authz.four-eyes.enforce=false`, its default).
- **2026-07-08** — ADR-0028 Phase 3 increment 2 (issue #604): collateral-adjusted LGD. The pure
  `Ifrs9.collateralAdjustedLgd` (openbank-libs-domain) + `LendingService.applyCollateral` wire the
  already-registered collateral into the ECL calculation for the first time — previously it was
  recorded but never consulted. Updated §1 (Collateral register & valuations, Risk parameters
  assets), §3 (new control block: negative-LGD floor, no-regression guarantee, currency-mismatch
  filter), §5 (new roadmap gaps: collateral registration has no four-eyes control, no valuation
  staleness bound, haircut calibration is a placeholder). No DB schema change (reads the existing
  `collateral` table); no new endpoint; rollback = revert the commit (LGD reverts to the flat
  placeholder for every loan, identical to before this increment).
- **2026-08-01** — ADR-0211 customer self-service intake. `CustomerIntakeResource`
  (`POST /api/v1/lending/intake/applications`) is the first entry point on this service reachable
  from outside the bank's staff, so §4's "an employee is behind every write" assumption no longer
  holds unqualified — new §9 states what replaces it. The control is a named-principal check in the
  handler, NOT `@RolesAllowed` and NOT rego: customer-edge's M2M token carries `ROLE_OPERATOR` and
  the interceptor classifies it as `HUMAN`, so neither layer can tell the edge from a person.
  Default OFF (`lending.intake.enabled=false`) and refuses everything while
  `lending.intake.caller-principal` is unset. No DB schema change; maker leg only, so the four-eyes
  disbursement control is untouched; rollback = revert the commit or leave the flag false.
- **2026-08-20** — Compliance-pack operator detail. The existing authenticated
  compliance-pack read endpoints now return the exact stored pack together with proposal/decision
  audit metadata so the admin console can inspect what was activated instead of showing only a
  hash. Authorization is unchanged (`ROLE_COMPLIANCE`/`ROLE_ADMIN` on the existing resource), no
  new endpoint, trust boundary, persistence, or write path is introduced, and the response contains
  the already-stored jurisdiction/product rule document rather than credentials or deployment
  configuration. Integration tests cover both pending and active projections. Rollback: revert the
  response projection and additive OpenAPI schema fields.
- **2026-09-04** — Issue #8364 PD/LGD calibration governance: risk parameters are now versioned
  end-to-end. `EclInputs.modelVersion` (validated non-blank, openbank-libs-domain) is bound by
  `ConservativeRiskParameterSource.MODEL_VERSION` and persisted on every `loan_provisioning` row
  (new `model_version` column, Flyway V10 — additive, DEFAULT-backfilled, rollback note in the
  migration). The threat this closes is a silent parameter edit: previously a change to the flat
  PD/LGD constants would have altered every future provision with no record of which parameter
  set produced which figure. Now a parameter change is inseparable from a version bump (same
  commit, review-enforced), the bound version is logged at startup, and the calibration replay
  harness (`openbank-simulation` `LendingEclCalibrationScenario`) quantifies the balance-sheet
  impact of a candidate parameter set before it merges. No new endpoint, no authz change, no
  behavior change to computed values (the defaults themselves are untouched). Rollback: revert
  the commit; the `model_version` column is additive and unread by pre-change code.
- **2026-09-07** — Creation-POST idempotency (ADR-0297, burn-down #8351): the two application
  creation POSTs (`/api/v1/lending/applications`, `/api/v1/lending/intake/applications`) accept
  an optional `Idempotency-Key` / `X-Request-ID` replayed for 300 s per party via the shared
  Redis `IdempotencyStore`; collateral registration replays the still-PENDING identical twin
  (caller tuple), closing the path where a transport retry stacked a duplicate a checker could
  approve twice — two approved identical items would double-count against the loan's LGD;
  compliance-pack proposals replay on the pack `contentHash` while PROPOSED; intake quotes are
  pure computations with no persistence. The 17 lifecycle POSTs were re-verified as guarded by
  the aggregate state machine. No new caller, route or role; the optional key changes nothing
  for clients that do not send it. Rollback: revert the commit.
- **2026-09-21** — **Own machine identity for disbursement / repayment (#10486 batch 1).** `TransactionServiceRestClient` (borrower credit/debit) and `LedgerRestClient` (loan journals) now mint their bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-lending` (`ROLE_API` only). transaction-service grants it `transaction.create` (`service-lending-transaction-create`) and ledger-service `ledger.create` (`service-lending-ledger-post`) — never `ledger.reverse`. **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/lending-service` (`client_secret`), projected by the `lending-service-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `transaction.create` and `ledger.create`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).
- **2026-09-24** — **New inbound listener: east-west mTLS on 8443 (#10618).** lending-service gains a
  parallel private-CA TLS listener on 8443 (server certificate `lending-service-internal-tls`, issued
  by the `openbank-ca` ClusterIssuer for `lending-service.lending.svc[.cluster.local]`; TLSv1.3),
  exposed on the `lending-service` and `lending-service-canary` Services. **Who may connect:**
  `quarkus.http.ssl.client-auth: required` is baked into the image from `application.yaml` under
  `%prod` (a build-time property, #10441), so a TLS handshake completes only for a caller presenting
  a client certificate that chains to the same private `openbank-ca` trust bundle (`ca.crt` of the
  mounted secret); the derived NetworkPolicy admits 8443 only from the namespaces already admitted
  to 8126 (same namespace, campaign, customer-edge, admin-ui). A client certificate authenticates
  the transport only — every request still needs a bearer token and passes the unchanged OPA/REST
  authorization, so no action becomes reachable that was not before. **No existing edge changes:**
  plain HTTP 8126 stays open (`insecure-requests: enabled`, #10505) for every current caller and for
  the probes, and no caller is repointed in this change; risk-engine's move to 8443 (and its
  namespace's NetworkPolicy admission) is a separate reviewed change. **STRIDE-S/I:** additive — a
  second, strictly stronger path to the same surface. Rollback: revert the commit (remove the
  listener env, port, volume and Certificate); 8126 is untouched throughout.
- **2026-10-11** — **The 8443 listener no longer accepts a client certificate as a login (#12511).**
  `client-auth: required` (2026-09-20 entries above) also registers Quarkus's mTLS authentication
  mechanism, which turned any certificate the private CA had signed into an authenticated
  `SecurityIdentity`: a workload holding a fleet-CA certificate and NO bearer reached `/api/*` as a
  logged-in principal (measured: 403 from authz instead of 401). `%prod` now restricts `/api/*` to
  `auth-mechanism: bearer` (the #12506 pattern), so the certificate is transport authentication only and
  the OIDC bearer is the only identity a route or OPA sees, identically on 8443 and the plain port.
  **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every 8443 caller
  already sends its own bearer. Proven by `LendingListenerAuthParityIT` (production listener shape, real
  HTTP; 1 of 4 failing without the change, 4 of 4 with it) and gated fleet-wide by `mtls-bearer-only`.
  Rollback: revert the commit (re-opens the path).


## 10. Credit-risk read surface (ADR-0230 D1, ADR-0213 D4) — STRIDE supplement

`CreditRiskResource` exposes five read-only endpoints under `/api/v1/lending/risk`
(`decisions`, `decisions/summary`, `portfolio`, `portfolio/summary`, `policy`) for the admin-ui credit-risk console
and notebook export. No mutation: the console renders decisions and never makes them
(ADR-0227 D4 keeps disposal in the approval inbox). What changes the trust picture is the
**breadth of one read**: a single call returns every evaluated applicant's affordability inputs
(income, existing debt service, age, residency) and the book-wide stage/ECL picture.

| STRIDE | Threat | Mitigation |
|---|---|---|
| **I**nfo disclosure | A role outside the credit desk reads every applicant's income and the whole book's impairment | Class-level `@RolesAllowed("ROLE_CREDIT_RISK","ROLE_COMPLIANCE","ROLE_LENDING_OFFICER","ROLE_ADMIN")` — the same set that may read the ADR-0214 evidence bundle, narrower than the class-level roles on `LendingResource`'s `GET /loans/{id}`; OPA `@Authorize(lending.list / lending.read)` on every method; `LendingSecurityTest` asserts no `@PermitAll` on this class too. `CreditRiskConsoleIT` refuses `ROLE_CUSTOMER` on all five paths. |
| **I**nfo disclosure | Bulk export of PII via `limit` | Clamped server-side to 1..1000 (`CreditRiskInsightService.MAX_LIMIT`); the endpoint is a console read, not a data feed — the warehouse (ADR-0022) is the sanctioned bulk path once the lending topic is wired to the sink (tracked). |
| **T**ampering | The console shows a ratio or outcome the engine did not evaluate | Views are decoded from the pinned evidence columns (`decision_*`, `policy_versions`, `decision_input_hash`) and from `loan_provisioning`, never recomputed; DSTI and DTI are persisted at evaluation, including existing debt service and outstanding debt. Historical missing ratios remain unknown rather than being recomputed under a different formula. |
| **R**epudiation | "Which policy produced this?" | Every row carries the pinned table versions and input hash; `/policy` reports `codeSeeded=true` while `StarterCreditPolicy` is the binding, so a reader knows the tables cannot have been changed without a reviewed commit. |
| **D**oS | Repeated book-wide reads | Two `GROUP BY` aggregates and two capped, indexed reads (`decided_engine_at`, `disbursed_at`, `(loan_id, period)`); no joins over installments. Same rate-limit posture as the other reads. |
| **S**poofing / **E**oP | n/a | No write path; no identity is taken from the request. |

### Credit-risk integrity controls (2026-09-09)

The portfolio summary aggregates the entire nonterminal book per currency. Missing, stale,
demonstration-model and pending-ledger records are counted explicitly and prevent a green ratio
in the admin UI. The capped detail endpoint is diagnostic only. API errors and invalid response
contracts render an error rather than a zero exposure. Override rates require a recorded human
actor and decision time. Stage 3 uses conditional default probability one; this correction does
not validate the remaining loss model. See [rollout prerequisites](../credit-risk-rollout.md).

- **2026-09-20** — **New outbound edge: product-catalog over private-CA mTLS (8443).** `RestCatalogLoanProfilePort`
  now reaches `product-catalog.accounts.svc:8443` with the client certificate `lending-internal-tls`
  (`%prod` TLS bucket `catalog-authority`, TLSv1.3). Previously `PRODUCT_CATALOG_URL` was unset in
  gitops and the client dialled `localhost:8104` inside this pod, so every loan-profile read failed (#10383).
  The calls are reads of the `/api/v2` catalog surface only; no mutation, no new principal, no money
  movement. **Risk class:** confidentiality and integrity of product/offering data in transit, now
  protected by mutual TLS rather than plaintext. Rollback: drop `PRODUCT_CATALOG_URL` and the
  `catalog-tls` volume.

- **2026-09-20** — **New outbound edge: consent-service over private-CA mTLS (8443).** `RestCreditOffersConsentAdapter`
  now reaches `consent-service.consent.svc:8443` with the client certificate `lending-internal-tls` (`%prod` TLS
  bucket `consent-authority`, TLSv1.3). Previously `CONSENT_SERVICE_URL` was unset in gitops and the
  client dialled `localhost:8107` inside this pod, so the consent check never left the process
  (#10383). The call is a read of `consent.validate` state only; no mutation, no new principal,
  no money movement. **Risk class:** confidentiality of consent state in transit, now protected by
  mutual TLS rather than plaintext. Rollback: drop `CONSENT_SERVICE_URL` and the `consent-tls` volume.
- **2026-09-21** — **Credit-offer eligibility admits ROLE_API at the RBAC gate (#10486 batch 4).** `GET /api/v1/lending/credit-offers/eligibility/{partyId}` gains method-level `@RolesAllowed(OPERATOR, ADMIN, API)` so campaign-service keeps asking once the shared client loses `ROLE_OPERATOR`. OPA is unchanged: only `service-account-openbank-services` is admitted (`service-credit-offer-eligibility`, lending enforces), so no other `ROLE_API` principal gains the read. It returns a yes/no decision and exposes no loan data. Rollback: revert the commit.
- **2026-09-21** — **Borrower account lookup moves to the service's own machine identity (#10486 batch 5).** `AccountServiceRestClient` (`GET /api/v1/accounts`, `account.list`) now mints its bearer from the NAMED oidc-client `m2m` the service already has for its ledger and transaction legs, Keycloak client `openbank-lending` (`ROLE_API` only), instead of the shared `openbank-services` client. account-service grants it exactly `account.list` (`service-lending-account-read`). **STRIDE-S/E:** no new credential; the existing `m2m` secret now also reaches `account.list`. **Repudiation improves:** the read names this service. Rollback: revert the commit (the client returns to the shared token).
- **2026-09-21** — **Credit-profile read moves to the service's own machine identity (#10486 batch 6).** `CreditProfileClient` (`GET /api/v1/analytics/credit-profile/{partyId}`) now mints its bearer from the NAMED oidc-client `m2m` the service already has, Keycloak client `openbank-lending` (`ROLE_API` only), instead of the shared `openbank-services` client. analytics-sink admits `ROLE_API` on that endpoint and narrows it with a Kotlin named-caller check (`requireNamedCreditProfileCaller`: copilot and lending only), because analytics-sink runs no OPA sidecar. **STRIDE-S/E:** no new credential; the existing `m2m` secret now also reaches the credit profile. **Repudiation improves:** the read names this service. Rollback: revert the commit (the client returns to the shared token).
- **2026-09-24** — **One-off four-eyes ledger backfill (#10746, root cause #6057).** New endpoints under `/api/v1/lending/ledger-backfill` re-post the GL history of loans whose journals never reached the ledger (disbursement, interest accrual, principal repayment, interest settlement/recognition, provisioning deltas). **Threats and controls:** (1) *Double posting* — every journal reuses the exact live idempotency reference (`loan:<id>:disbursement`, `loan:<id>:inst:<n>:accrual|principal|interest`, `loan:<id>:provisioning:<period>`), so a re-run or a later live posting of the same event replays to the one journal in ledger; proven by `LedgerBackfillIT` with a sabotage (a non-deterministic reference produced 19 journals for 13 legs). (2) *Moving customer money* — the backfill depends only on `LedgerPostingPort`; the borrower-credit port is never injected or called (asserted in the IT). The disbursement's cash leg stays on Customer Cash Clearing, exactly as the live posting books it, and no deposit-control or customer balance is created. (3) *Single-actor execution* — propose/decide/execute with `Proposal.approve` refusing checker == maker (`MakerCheckerViolation`, 422); the approval binds a SHA-256 plan hash, and execution refuses if the book moved since. (4) *Rewriting closed history* — journals are booked on a cut-over date that must be today or later (the open accounting day) and carry the original business date as `valueDate`; nothing is back-dated into TIED_OUT days or a drafted period. (5) *Privilege* — `@RolesAllowed("ROLE_ADMIN")`; `lending_rest_ext.rego` vetoes every `lending.ledgerBackfill.*` for any `service-account-*` and for any principal without ROLE_ADMIN (rego tests). (6) *Concurrent execution* — a conditional DB lease (`claimExecution`) admits one run at a time. Audit: `lending.ledger_backfill.transition` outbox events (proposed/decided/started/executed/partial) and the `ledger_backfill_request` row. Unsupported loan shapes (non-ACTIVE, rescheduled, restructured) refuse the whole plan rather than approximate it. Rollback: stop using the endpoints; per-journal reversal via ledger `reverseJournal`.

- **2026-09-25 — Bounded party-application read for Customer 360.** The existing
  `GET /api/v1/lending/applications` accepts an optional `limit` of 1–200 and
  returns the newest `(createdAt, id)` rows from a database-limited query. The
  required `partyId`, class role check and `lending.list` authorization remain in
  force; the response DTO is unchanged. A limit does not grant portfolio or
  cross-borrower access. Omitting it preserves the existing complete list, so
  an authorized caller can still request a large history; caller rate limits and
  the Customer 360 BFF's compliance permission and response-size cap remain
  necessary. This read supplies application context only: it does not establish
  guarantor, shared collateral or exposure facts for ADR-0307. Rollback omits the
  parameter and disables the graph feed if the complete response is too large.
- **2026-09-26** — **Ledger backfill reports idempotent replays instead of counting them as posted (#10904).** A second request for an already-executed plan replayed all 352 legs on the sandbox, booked nothing, and still reported `loansPosted: 44`. The ledger client edge gains `postJournalWithHeaders` (same `POST /api/v1/journals`, same m2m OIDC filter, same retry/timeout/circuit-breaker guard) to read ledger-service's `Idempotent-Replayed` header (#10906). Each loan is POSTED, ALREADY_POSTED, UNCONFIRMED (no header, e.g. an older ledger) or FAILED, and an implementation that cannot tell answers UNCONFIRMED, never POSTED. `propose` also refuses (409) a plan another request already APPROVED or EXECUTED. **STRIDE-R:** the audit record can now tell a posting from a no-op. **STRIDE-T:** no journal content, key or amount changes, and the request body is the one `post` sends. A retry after a lost response reads as ALREADY_POSTED for a journal the first attempt booked; that is "the ledger held it when asked", which is what the operator needs. Rollback: revert; the ledger header is additive and harmless unread.
- **2026-09-26** — **Four-eyes void of the synthetic back-posted loans (#10969).** The 44 loans the ledger backfill posted were never paid out, so they are cancelled rather than disbursed. `.../ledger-backfill/voids` (plan, propose, decide, execute, history) mirrors the backfill's controls exactly. It uses the same four `lending.ledgerBackfill.*` OPA actions, so the rego prefix rules apply unchanged: humans only, ROLE_FINANCE or ROLE_ADMIN, every service account vetoed. Maker != checker is enforced by `Proposal`. The plan hash binds the approval, and a DB lease admits one run at a time (V20 `ledger_backfill_void_request`). A void must name an EXECUTED backfill request and re-plans that request's own scope, restricted to loans still ACTIVE, so it can reach no other loan. Each leg is re-sent under its live reference (normally a replay) and then offset by a mirror `void:<reference>` with the amount negated, so every loan nets to zero in the GL whatever the ledger held. Only a fully offset loan moves to UNWOUND, with the standard `credit.loan.transition` evidence event. **STRIDE-T/E:** no new write path. It posts only through `LedgerPostingPort`, has no dependency on the borrower-credit port and cannot move customer money. **STRIDE-R:** a `lending.ledger_backfill_void.transition` audit event covers every four-eyes step, and `last_result` reports `originalsBookedNow` (expected 0), so a leg the ledger never had is visible rather than silently booked and offset. The status is set directly, not through the termination flow, because UNWOUND there also releases the allowance and would book a provision release on top of the mirrored provisioning legs. Rollback: stop using the endpoints. The mirrors are ordinary journals and can be offset in turn.
- **2026-09-30** — **The void's mirror journals actually post (#11487).** The void built each mirror as the original posting with the amount negated, and `LendingJournalFactory` passed the negative value straight into the journal lines. ledger-service stores lines under `CHECK (amount > 0)` and refused every one: on the sandbox the first real execution reported 44/44 loans FAILED (72 constraint violations), so nothing was posted and no loan moved. A negative amount now means the reversal of that posting kind: the two sides swap and the absolute value is booked, the convention provisioning deltas already used. Live flows only ever post positive amounts, so their journals are unchanged. **Why tests missed it:** `LedgerBackfillIT`'s stub ledger stored domain postings and never built lines; it now builds them with the real factory and refuses a non-positive line as the ledger does (without the fix, 2 of its 14 tests fail). **STRIDE-T:** no new write path, no new caller; a mirror remains an ordinary journal offset by its own reference.
- **2026-09-29** — **A recorded repayment debits the borrower's own account (#11487).** `recordRepayment` booked the installment's cash as received (Dr Funding Clearing) but never took it from the borrower, so every repayment left clearing holding cash no customer paid. It now debits the borrower's CURRENT account in the loan currency for principal + interest through transaction-service (`BorrowerCreditPort.debit`, description "Loan repayment") BEFORE marking the installment paid and posting. **Threats and controls:** (1) *Double charge* — the reference is per installment (`loan:<id>:inst:<n>:repayment-debit`, held in `LoanCashReferences`), so a retried call replays in transaction-service; (2) *Booking cash that never arrived* — a missing current account or a refused debit (e.g. insufficient funds) fails the call before `markPaid` and the ledger post, so no installment is paid without the money moving (unit tests assert nothing is marked or posted in both cases); (3) *Contract drift* — a new Pact interaction pins the DEBIT shape (source = borrower, no target) and transaction-service's `@PactFolder` replay verifies it. **STRIDE-T:** the debit amount comes from the stored schedule row, never from the request. **Residual:** as with the disbursement (#3850), the debit and the ledger post are not atomic; a ledger failure after the debit leaves the installment paid and debited but unposted, and needs operator attention. Rollback: revert; repayments return to ledger-only.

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

- **2026-10-01** — **Human loan contract number (#11107).** Every loan now carries an immutable
  `contract_number` of the form `UV-<origination year (UTC)>-<per-year sequence, zero-padded to at
  least six digits>` (e.g. `UV-2026-000123`), so risk officers and the console stop reading UUID
  prefixes. V24 adds the column, backfills existing loans deterministically (per UTC year of
  `created_at`, ordered by `created_at, id`), then sets NOT NULL, UNIQUE and a format CHECK. It is
  generated by the database: `next_loan_contract_number(year)` upserts one counter row per year,
  and that row lock serialises concurrent creators; the repository draws the number in the same
  transaction as the INSERT, and a BEFORE INSERT trigger is the backstop for raw inserts. A BEFORE
  UPDATE trigger rejects any change. The number is exposed on the loan reads, on `LoanBookEntry`
  (the risk engine's loan-book pull, which now carries it into `Instrument.contractNumber`), and as
  an optional `contractNumber` field on `loan.disbursed`. **STRIDE-T:** the number is assigned by
  the database, never taken from a request, and cannot be rewritten even by a direct UPDATE. Money
  is unaffected: it is not a ledger reference, not an idempotency key and not in the risk engine's
  input hash. **STRIDE-I:** it encodes only the origination year and a per-year count, so it shows
  roughly how many loans the bank books a year to anyone who sees one. That is acceptable for a
  contract reference printed on customer documents, and it carries no party data. **STRIDE-D:** the
  per-year counter row serialises loan creation for the length of the creating transaction. That
  transaction is the short `save` in `LoanRepositoryImpl`, not the disbursement saga. **Residual:**
  the sequence is gap-tolerant, not gap-free: nothing may infer a missing loan from a missing
  number. Rollback: see V24's `-- Rollback:` note. Numbers already shown to customers cannot be
  recalled.

## 11. Provisioning date rollover evidence (issue #10275)

**Threat:** A process stops after a subset of loan allowances commits. On the next day the scheduler
uses a new reporting key and can mark that newer day healthy while yesterday has no complete book.
Replaying the older key from current installments, collateral, loan status and risk parameters would
misstate historical facts and could post a false delta to the ledger.

**Control:** `provisioning_cycle_run` is committed before any loan-level posting. A crash retains
`RUNNING`; a failed or unreadable coverage check retains `INCOMPLETE`. Days with no scheduler run
since the last recorded date become `MISSED` on the next start. Only a zero-missing check may
write `COMPLETE`. The scheduler queries all earlier non-complete dates before recording workflow
success, exposes their count as a gauge, and the lending alert pages when it is nonzero. The row
contains a date and counts, not borrower identifiers. An old gap is retained for independently
reviewed reconciliation on the actual correction date; the scheduler never backdates current facts.
V26 also appends one STARTED and at most one result event per attempt in
`provisioning_cycle_attempt`; same-date retries retain their earlier measured shortfall, and a
stale attempt ID cannot overwrite the newer attempt's status.

**Residual risk:** This change detects and preserves a prior-date gap but does not reconstruct the
historical eligible population or implement a reviewed closure operation. Direct mutation of the
run or attempt rows would defeat the control; operational access to the database remains privileged and the
reconciliation case must retain the approval and adjustment references. The existing `(loan_id,
period)` uniqueness, per-loan lock and allowance outbox references are not weakened.

**Accepted residual risk (owner decision, 2026-10-01):** this slice is accepted as DETECTOR-ONLY.
It records `RUNNING`/`INCOMPLETE`/`MISSED` evidence, verifies current-date coverage and withholds
workflow success until zero eligible exposures are missing; it posts no journal for any date other
than the current reporting date and never replays a past date from current inputs. Until #10275
delivers historical-input-backed recovery or a reviewed reconciliation operation, a detected
prior-date gap stays open and is closed only by a controlled manual correction. The
historical-replay / reconciliation policy is tracked in #10275.

## Machine-caller identity binding (#12448)

The customer self-service intake, quote, credit-journey and financial-health endpoints admit only customer-edge. That caller is recognised by `ServiceAccountIdentity` (openbank-libs-runtime): a verified JWT whose `azp` is the configured client and whose `preferred_username` is that client's own `service-account-<azp>`. It is never recognised by the principal name, which Quarkus takes from a username claim. A token carrying the edge's username but issued to another client, or a human token issued through the edge client, is refused with 403.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.


### Durable accrual evidence and retry boundary (#13708)

The accrual loop commits a complete immutable dated journal request before the remote money call.
It accepts only a POSTED, nonzero journal identity with the persisted deterministic transaction ID
and matching provider entry date. Current time, a successful transport, a batch's returned count,
or a missing response date cannot substitute for that receipt. Retries replay the same request;
a closed-day refusal never silently changes its date or idempotency identity.

The progress row, installment mark, existing accrual outbox event and per-day item/journal counters
complete in one local transaction. A conditional completion and unique journal identity prevent
recounting or assigning one journal to different intents. A committed prefix survives a later batch
failure. A remote acknowledgement followed by local failure leaves a pending intent, which blocks
RAN until an exact idempotent retry reconciles it. Completion re-locks the persisted installment and
intent, validates their economic facts, and builds the event from persisted facts rather than a
caller-supplied snapshot. Day rows are acquired in date order.

Intent metadata follows installment erasure through its foreign key; no new personal-data retention
period or permanent identity tombstone is introduced. Deleting unresolved evidence leaves only a
scoped, non-identifying aggregate reconciliation refusal for the affected work/requested dates.
Ordinary successful runs cannot clear this uncertainty. Existing controlled ledger reconciliation
or waiver is required for disposition. Rollback retains additive V28 evidence and pending intents.

- **2026-11-04** — **Product-catalog read moves to this service's own M2M identity.** `ProductCatalogLoanClient` (published loan revision read) now authenticates with the named OIDC client `m2m` (`openbank-lending`, ROLE_API plus the narrow `catalog:read` scope) instead of the shared `openbank-services` principal. product-catalog admits it by name on `catalog.read` only (`service-named-catalog-read`); `catalog.list` and all writes stay closed. **STRIDE-S/E:** narrows the shared principal's reach and attributes catalog reads to this service. The edge, its payload and the credential source (this service's existing client secret) are unchanged. **Residual:** if the live client lacks `catalog:read`, the read is denied once product-catalog enforces authorization (it is advisory today). **Rollback:** revert.

The close producer refreshes completed days in the configured recovery window and the current /
immediately preceding calendar month. Incomplete source work emits an attributable, retry-stable
REFUSED receipt, revoking an earlier RAN even before any new journal exists. Recent closed days
remain observable; later receipts invalidate monthly readiness and never rewrite at-close facts.
The wider bounded scan requires production-volume timing before activation.

Allowance delivery acknowledgements are retained independently of the disposable SENT outbox.
V30 records them atomically with SENT, archives only surviving acknowledgements and retains an
explicit coverage boundary. An existing database's earlier unverified dates remain REFUSED;
purged delivery history is never inferred from current loan balances or a successful sweep.
The migration briefly excludes writers/retention while establishing this boundary; schedule it
under the retained deployment hold. Rollback retains receipts, coverage and financial history.

- **2026-11-09 — Missing-job obligation review correction (#13167).** A missing run cannot be erased by disabling its scheduler after REFUSED: observed `(business_date, job)` obligations are insert-only and retained independently of real run receipts. The observation transaction reads the retained union and all legacy run keys before reporting. It creates no completion, journal, or new authorization. Run completion or an attributable ledger waiver is still required; never infer unobserved historical schedules. Rollback retains both evidence tables. Existing holds and shadow/off defaults remain.

### Recorded signature receipt

The explicit signature command persists the artefact hash, receipt timestamp, `SIGNED` state and
matching outbox evidence in the application transaction (#9890). A competing sign cannot replace
the recorded value. Earlier rows have unknown receipt time. Lending retains the existing
application-based access boundary for the timestamp.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## ADR-0380 market scope at loan application

Lending checks the distribution countries from the catalogue's published-product read before
persisting a catalogue-backed Czech loan application. A caller-selected offering available only
outside CZ is refused. For scoped offerings the application uses server-side CZ jurisdiction and
rejects a contradictory jurisdiction supplied by a caller. Missing distribution metadata retains
the existing domestic compatibility
path for historical offerings and older catalogue replicas. The catalogue response carries current
distribution metadata alongside the effective revision. It carries no grant or customer evidence.

The authorizing boundary is the lending application service. The adapter validates country codes
with `openbank-libs-market`. Tests cover a foreign-only offering leaving no application, malformed
catalogue country codes, and the existing unscoped application path. Cross-border origination still
requires the catalogue commitment fence and verified subject evidence.

Residual: a malformed catalogue country code (like any other malformed catalogue field in
`toProfile`) raises `IllegalArgumentException`, so the application answers 400 rather than a
catalogue-unavailable refusal. It fails closed: no application is persisted. Only the status code
misattributes the fault to the caller. Lending has no catalogue-unavailable outcome yet, and adding
one belongs with the other `toProfile` validation errors, not with this check alone.

### Durable catalogue-backed signature (ADR-0380)

The signature endpoint records an intent for the authenticated signer against the application's
pinned product revision. Taking over work from PostgreSQL never reconstructs actor, artefact or
product evidence from a new caller. A row lock serializes the signature transition with other
origination state changes. The signature, outbox and completion marker commit together.
The scheduler restores the stored synthetic taint before publishing evidence.

### Passport loan authorization

Application clients can supply a grant selector. The catalogue returns the verified route only for
the party and exact published revision. Lending persists the verified mode and establishment atomically. Each staged action has a
distinct catalogue operation and checks permission before writing the signature or loan.
The application database blocks concurrent withdrawal or expiry while a matching commitment can
still succeed. Recovery keeps the operation ID, audit actor, destination and economic date.
The catalogue preserves exact refusals and the ledger and borrower credit use stable references.

A FOS receipt cannot authorize a BRANCH commitment. Catalogue checks the approved mode and exact
establishment under the grant lock before admitting an action or returning the matching receipt.
Until B2 routes the loan and cash entries to branch books, normal runtime refuses branch origination
and branch commitment execution, including replay. Synthetic integration tests exercise the shared
recovery path, the revocation race and refusal before any loan or borrower credit is created.

Branch disbursement derives its book from the immutable catalogue route and checks the matching
posted receipt before releasing the borrower credit. The recovery scheduler uses the original
journal key and borrower credit key after an unknown outcome. Bank-wide cash settlement continues
to use the Transaction service idempotency fence.

Residual (durable signature recovery): a `lending_signature_intent` row whose application has left
`AWAITING_SIGNATURE` without the intent's signature being applied (withdrawn, expired or declined)
stays pending. `finishSignatureIntent` refuses it on every claim, and `SignatureRecoveryScheduler`
reclaims it each lease, logging a warning. An intent whose signature is already recorded is left
pending in the same way. Neither path writes a signature or emits a transition, so this fails
closed; the cost is retry noise and a pending backlog. Closing an intent as abandoned needs its own
terminal state. `completed_at` means the signature was applied and is evidence, so it must not be
reused for that. Tracked as #16993.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.


## 16. Read-only officer dossier for the credit copilot (2026-12-15)

`GET /api/v1/lending/applications/{id}/officer-dossier` exposes a persisted, read-only evidence view to
the same operator/officer/risk/compliance roles and `lending.read` object authorization as the underlying
application. The caller's bearer is forwarded by agent-service, so lending remains the authorization boundary for generation, brief reads,
latest restoration and feedback. The resource class path is `/api/v1/lending`; only the method path
contains `/applications/{id}/officer-dossier`, preventing shadowing of the existing application routes.

The dossier contains source pointers and values, deterministic policy output and open evidence items. It
is data for an untrusted-model boundary, not a new decision command. No model output is written back to
the application, policy, pricing or disbursement tables. Generated briefs and officer feedback belong to
agent-service. The generated NetworkPolicy permits ingress from `platform` on the existing service ports;
it creates no public endpoint and no write permission.

Residual risks are the same as for the source data: no-op bureau and flat PD/LGD placeholders are not
production-grade credit evidence. A cited brief can faithfully reproduce incomplete source evidence, so
exact citations are not proof of creditworthiness. Business evaluation and real bureau/model validation
remain mandatory before any production credit-decision support claim.

## 2026-12-24 — Repayment of an amount, split by the pinned allocation order (ADR-0264 phase D)

`POST /api/v1/lending/loans/{id}/repayments` adds a money-path command under the existing `lending.repay`
action and the class roles. No new caller, credential, topic or outbound service.

- **Tampering / double charge.** The split, its amounts and every reference are committed before the
  borrower is debited, and a retry replays them. Because the ledger and transaction-service deduplicate on
  the reference without comparing the payload, a reference is never used with a second amount: each
  repayment has its own, and database triggers refuse to rewrite a receipt or its split.
- **Concurrency.** The split is decided under the loan row lock, and a partial unique index allows one
  unfinished repayment per loan. Write-off, reschedule, settlement quote, settlement and withdrawal refuse
  while one is unfinished, so the same principal cannot leave the ledger twice.
- **Income recognition.** Interest is accrued in full through the existing accrual intent before any part
  of it is settled, so neither a partial payment nor the scheduled pass can recognize it again. Interest
  that is not due yet is accrued only after the debit is confirmed.
- **Money taken, then stuck.** Due interest is accrued before the debit. An accrual the ledger refuses with
  exactly `ACCOUNTING_DAY_CLOSED` moves to the open bank day under the same reference, amount and value
  date, by compare-and-set on the stored request. This cannot book twice: the ledger looks the reference up
  before its day lock, and a closed day never reopens. Lines after the debit are dated for the open day at
  each attempt.
- **Repudiation.** The receipt records the authenticated actor, the bank day and the pinned order.
- **Debit outcome.** transaction-service answers a failed transaction with 201. A repayment is confirmed
  only by status `COMPLETED`; `FAILED` is a refusal. A 400 or 404 rejection is a refusal only when it
  answers the single debit request ever sent; anything else stays unknown. A confirmed debit is recorded
  and a database check then forbids the refusal.
- **Availability of the loan.** An unfinished repayment blocks its loan. A bounded job retries it through
  the same steps, gauges report the number and the age of unfinished repayments, and
  `LendingRepaymentPendingTooLong` alerts on the age.
- **Race with a backfill void.** The void compares the loan's legs with the approved plan under the loan
  lock and commits a mark before its first ledger leg, then compares again before the loan is unwound.
  Repayment, accrual, provisioning, write-off, reschedule and every termination step check that mark under
  the same lock. A void that stopped half way stays marked and can always be resumed.
- **Information disclosure.** An unknown outcome answers a fixed text on both repayment endpoints; the
  downstream failure is only logged.

Residual: some repayments stay unfinished and block the loan until someone investigates; there is no manual
override. Without a confirmed debit: the first request had no answer and every later one is rejected; the
transaction stays `PENDING` or was `REVERSED`; transaction-service keeps answering 403, 409 or 422. With one:
the ledger keeps refusing a line, for example for an inactive GL account. While pods of the previous version
still run, one of them can charge a partly settled installment in full, so the new endpoint must not be used
until they are gone. A partial
payment is not visible to consumers of `loan.exposure_fact` until its installment is fully paid. Loans
originated before the order was pinned use the default order.

## 2026-12-24 — Settlement and withdrawal commit their amounts before posting (#20399)

No new caller, action, credential, topic or outbound service. `settle` and `withdrawal` posted to the ledger
inside the loan transaction and recomputed their amounts on a retry. The ledger answers a repeated reference
with the first journal and compares no amounts, so a repayment (or, for a withdrawal, a day) between two
attempts left the older amounts booked.

- **Tampering.** The amounts, references, quote and day are committed to `loan_exit` under the loan row lock
  before the first posting. A retry replays them and decides nothing again. The primary key allows one exit
  per loan, and a trigger refuses any later change except the completion and the next recovery time.
- **Concurrency.** While an exit is open, both repayment endpoints, write-off, reschedule, a backfill void
  and every other termination step are refused under the same lock, and no interest accrual can start.
  Two pods that finish the same exit post the same references; only the first completion moves the loan.
- **Synthetic origin.** Every attempt posts to the ledger with the origin stored when the exit was decided, not
  that of the request that retries it, so a retry cannot turn a real settlement into a synthetic one. The loan
  events do not carry the origin: lending writes them as real whatever the request was, for exits as elsewhere.
- **Older pods.** Triggers on `loan`, `installment` and `loan_repayment` refuse the same changes from a
  version that does not know the table.
- **Repudiation.** The row keeps the actor who asked, the time and the bank day. Status changes are
  attributed to that actor even when the recovery job finishes them.
- **Expired authority.** The quote's validity and the cooling-off window are checked when the exit is
  decided. A retry finishes an accepted request later; it cannot start one.
- **Denial of service.** An open exit freezes its loan. The recovery job retries it, gauges report the number
  and the age, and `LendingExitOpenTooLong` alerts on the age.
- **Information disclosure.** An unfinished exit answers a fixed text; the downstream failure is only logged.

Residual: an exit the ledger keeps refusing stays open until the cause is fixed, and there is no manual
override. While older pods run, one from before V43 debits the borrower before it is refused, and an old
write-off or reschedule may post before it is refused, so do not settle, withdraw, write off or reschedule
until the rollout is fully promoted. A canary abort brings the old version back, and it cannot finish an open
exit. Failed
attempts of the previous version left no record; V45 lists the ledger references to check. If one is retried
unchecked, the exit completes over the old journal; lending compares the amount the ledger answers with, logs
the reference and counts it, but does not stop. Write-off and
reschedule still compute their amounts inside the transaction that posts them. A withdrawal counts an
accrual that has begun on the loan as recognized and is recorded at once, so an unfinished
accrual does not affect the borrower's deadline. A pending repayment still does: it refuses the withdrawal
without a record (#20511). The accrual is finished, always with real origin, before the withdrawal can complete.
An accrual that recognizes more interest than the days drawn earned is booked in full and not reversed,
whether it was finished before the withdrawal or by it.

## 2026-12-30 — Settlement finishes a begun accrual before it closes the loan

No new caller, action, credential, topic or outbound service. A settlement used to skip the
accrual finish that a withdrawal already runs, so an intent the pass had begun could still
complete after the loan closed, because `complete()` does not re-check the freeze.

- **Tampering / integrity.** Settlement now finishes every begun accrual, always with real
  origin, before it posts the quoted amounts. The quote itself is unchanged: finishing the
  accrual books the installment interest the pass already committed, it does not rewrite the
  settlement principal or compensation.
- **Concurrency.** The open exit still refuses a new accrual. A retry or the recovery job
  finishes the same stored intent, then the same settlement references.
- **Denial of service.** A settlement now also waits for the ledger to accept the begun accrual. While the
  ledger refuses it, the settlement answers 503, the exit stays open and the loan stays frozen.
  `LendingExitOpenTooLong` reports it; there is no manual override.

Residual: the finished accrual debits Interest Receivable, but the settlement credits the quoted
principal and day interest to Loans Receivable, so the receivable stays open (#20510). An accrual completed before the settlement already
did the same. Income is not booked twice.

## 2026-12-24 — Product-IR shadow comparison of repayments (ADR-0352 phase 3)

Lending keeps deciding every repayment. A background job decides it again with the signed product IR of the
loan's catalog revision and records whether the two agree. New outbound edges, both from the job only:
`GET /api/v2/revisions/{id}` on product-catalog with the existing client identity, and OpenBao Transit
`verify` over TLS. No new endpoint, topic or caller. The service gets its own Kubernetes ServiceAccount.

- **Tampering with the decision.** No repayment reads the shadow's tables or its result, and there is no
  setting that lets the IR decide.
- **Forged or swapped IR.** An IR is evaluated only after its publish signature verified and only when it is
  exactly the identity recorded on the loan at origination (product, revision, number, IR version, hash).
  The local copy is written after that check, and a trigger refuses to change it. An accepted key that is
  neither dual-required nor declared classical-only refuses the boot.
- **False evidence.** What cannot be compared is counted by reason and never as agreement: an unknown pin, a
  revision without IR, an incomplete signed identity, failed or disabled verification, a rule reading a fact lending does not supply, and
  an installment repayment, which the IR's rule does not describe. Loans older than the pin stay unknown.
  Only the run that holds an input's claim can write its outcome, and an outcome is counted only once written,
  so a stalled run can neither overwrite a finished comparison nor count it twice. A failure of lending's own
  database, the catalog or the OpenBao login is retried for about 5 days and never recorded as a verdict.
- **Denial of service.** The input is one more insert in the transaction that commits the intent, before any
  money moves; if it fails, that repayment fails with nothing debited. The catalog, OpenBao and the
  comparator are never called from a repayment. A refused amount is recorded in a separate transaction after
  the rollback, which adds one insert, or at most 2 seconds, to the latency of that refusal and cannot change it.
- **Information disclosure.** The queue holds loan amounts but no party id. They are erased when the
  comparison agrees or can never be made, and otherwise after 30 days; the finished row itself is deleted after 180 days. Metrics and logs carry product codes,
  rule ids and component names, never amounts or loan ids beyond a failed capture's warning.
- **Elevation of privilege.** The OpenBao role `lending-ir-verify` is bound to the ServiceAccount
  `lending-service` in namespace `lending` and may only verify under the two publish keys. A consumer that
  could sign could forge the revision it checks.

Residual: a caller that repeats refused amounts under new keys adds one small row per request; the endpoint
needs a credit role, and the rows' amounts expire. A shadow that is switched off processes nothing, which
`ProductShadowStalled` reports; one that cannot verify compares nothing, which `ProductShadowComparedNothing`
reports. Neither collects evidence. Rollback: `LENDING_PRODUCT_SHADOW_ENABLED=false`, or
the previous version, which ignores V44.
