# Threat Model — openbank-settlement-service (ADR-0101 Temporal P3)

Date: 2026-06-19
Status: Current
Author(s): OpenBank platform
Reviewed by: (pending 2nd approval — money-path rule)

---

## Service overview

`openbank-settlement-service` orchestrates the three-step money movement for interbank and
intraday settlement: **debit payer → credit payee → book to ledger**. It is the root cause
origin of the settlement money-bug (found 2026-06-19) and the primary motivation for ADR-0101
Temporal migration: the hand-rolled saga had no explicit intermediate-state timeout, allowing
the saga to hang indefinitely without compensation.

This document covers the Temporal-based replacement workflow and its security posture.

---

## Assets

| Asset | Sensitivity | Owner |
|-------|-------------|-------|
| Settlement DB (CNPG `settlement-db`) | HIGH — holds debit/credit state | platform |
| Temporal workflow history (namespace `openbank-settlement`) | HIGH — full execution trace | platform |
| Payer account balance (via `balance-service` port) | CRITICAL | balance-service |
| Payee account balance | CRITICAL | balance-service |
| Ledger entries (via `ledger-service` port) | CRITICAL | ledger-service |

---

## Trust boundary

```
[caller] ──HTTPS (OIDC)──▶ POST /api/v1/settlements ─▶ [settlement-service] ─▶ [settlements DB]
                                          │ originate → settle
                                          ▼
[Temporal server] ──gRPC (no transport auth)──▶ [settlement-service worker]
                                          │
                                ┌─────────┼──────────┐
                                ▼         ▼          ▼
                          debit-port  credit-port  ledger-port
                          (balance)   (balance)   (ledger)
```

*(Corrected 2026-08-27, #6066: this edge previously read `gRPC (mTLS)`, contradicting the S1
row below, which was corrected on 2026-08-20 by #6055 and states that it is not mTLS. The
diagram is now consistent with S1 — `TemporalClientProducer` builds
`WorkflowServiceStubsOptions` with a target and an optional metrics scope and nothing else, the
Temporal HelmRelease configures no frontend TLS, and no API key or namespace token is
configured anywhere, so the edge carries no transport authentication at all rather than merely
no mTLS. What does constrain it is stated in S1 and Residual risk 2.)*

The settlement-service worker receives workflow tasks from Temporal over gRPC. The worker calls
three downstream ports. Each port call is an activity — idempotency-keyed so Temporal can replay
without double-execution.

**Origination boundary (added with DB persistence + REST origination).** `POST /api/v1/settlements`
creates a PENDING settlement and starts its workflow. It is a money-movement trigger, so it is
gated by `@RolesAllowed(SERVICE, OPERATOR, ADMIN)` (coarse) **and** the fine-grained
`settlement.create` OPA action (advisory until the settlement OPA policy lands — see Residual
risks). Settlements are now persisted in the `settlements` table (DB-backed Panache repository,
replacing the former in-memory stub), so settlement state is durable across restarts and auditable.

---

## Threat enumeration (STRIDE)

### S — Spoofing

| ID | Threat | Mitigation |
|----|--------|------------|
| S1 | Attacker impersonates Temporal server, injects malicious workflow tasks | **Corrected 2026-08-20 (#6055) — neither control named here exists; see Residual risk 2.** `OpaActivityInterceptor` is present in no Kotlin source in this repository, and the worker↔frontend connection is not mTLS: `TemporalClientProducer` (`openbank-libs-temporal`, the single fleet-wide producer) builds `WorkflowServiceStubsOptions` with a target and nothing else — no SSL context — and the Temporal HelmRelease configures no TLS either. What actually constrains this edge: the `temporal-platform-ingress` NetworkPolicy admits port 7233 only from an explicit namespace allow-list, and the Temporal SDK dispatches only the activity types the worker registered (`SettlementActivitiesImpl`), so an unregistered activity name is not dispatchable at all. Transport authentication on this edge is unbuilt fleet-wide and tracked in #6066. |
| S2 | Attacker impersonates settlement-service to call balance/ledger | Corrected 2026-08-16 (#3921) — see note below. `debit-port`/`credit-port`/`ledger-port` are `OidcClientRequestReactiveFilter`-backed REST clients (`BalanceRestClient`, `LedgerRestClient`) that attach a client-credentials bearer token from `quarkus.oidc-client`, the confidential `openbank-services` Keycloak client (`OIDC_CLIENT_SECRET` Vault-projected, never in git); OPA authz on the balance/ledger REST receivers checks that identity |

### T — Tampering

| ID | Threat | Mitigation |
|----|--------|------------|
| T1 | Replayed debit or reversal activity moves money twice | Corrected 2026-08-20 (#6037). The reference id is **not** `workflowRunId + activityId` as this row previously claimed — that would change on every workflow run and defeat the guard. It is a pure function of the settlement id (`settlement-debit-<id>`, `settlement-credit-<id>`, and for compensation `settlement-debit-reversal-<id>` / `settlement-credit-reversal-<id>`), so every Temporal retry re-sends an identical key. balance-service deduplicates durably on the `balance_movement` primary key `(account_id, currency, reference_id, operation)`, applying mutation and marker in one transaction and answering a duplicate 200 with `applied = false`. The reversal namespace is deliberately distinct from the forward one rather than relying on `operation` alone to separate the rows. |
| T2 | Settlement DB record modified out-of-band (bypassing workflow) | Postgres row-level security; audit trail in `openbank-libs/audit` |
| T3 | Temporal workflow history modified | Temporal's history is append-only; CNPG backups every 30 days |

### R — Repudiation

| ID | Threat | Mitigation |
|----|--------|------------|
| R1 | Settlement denied by payer ("I never authorised this") | Temporal workflow execution ID links to the initiating payment ID in `sepa-payment-service` / `domestic-payment-service`; full chain queryable from admin UI |
| R2 | Compensation claimed to have run when it did not | **This threat was realised, not mitigated, from ADR-0101 P3 until #6037.** The cited mitigation — "compensation activities update status to `REVERSED`/`CREDITED_REVERSED`/`LEDGER_REVERSED` atomically" — *was* the defect: updating the status column was the **only** thing `reverseDebit`/`reverseCredit`/`reverseBookToLedger` did. They logged `"stub: wire reversal to balance-service"` and returned success, so the status row asserted an unwind that had moved no money. Now: the two balance reversals issue real counter-movements to balance-service before writing a status, a refused reversal is recorded as `REVERSAL_FAILED` (not as success), and the ledger reversal — which #6410 made reachable at all, and which now reads the ledger back before reporting — records `LEDGER_REVERSAL_UNSUPPORTED` with a non-retryable `ApplicationFailure` only for a journal confirmed to exist, `LEDGER_NOT_POSTED` when the ledger holds none, and `LEDGER_STATE_UNKNOWN` when it could not be asked. Verified by `SettlementReversalIT`, which asserts the outbound HTTP request over real HTTP and the resulting row over plain JDBC — a mocked port cannot tell a counterparty call from a no-op. |

### I — Information disclosure

| ID | Threat | Mitigation |
|----|--------|------------|
| I1 | Temporal workflow history contains PII (account IDs, amounts) | Namespace `openbank-settlement` restricted to internal OIDC audience (ADR-0056); GDPR retention policy 90 days |
| I2 | Logs leak account numbers | Loggers use settlementId (UUID), not account numbers |

### D — Denial of service

| ID | Threat | Mitigation |
|----|--------|------------|
| D1 | Temporal server unavailable, blocks all settlement | Feature flag `openbank.temporal.enabled` — legacy path coexists; flip to false for emergency fallback |
| D2 | Activity storm (mass settlement retry) | `scheduleToCloseTimeout=2h`, `maxAttempts=5`, exponential backoff — bounded blast radius |

### E — Elevation of privilege

| ID | Threat | Mitigation |
|----|--------|------------|
| E1 | Attacker injects a workflow that calls `reverseBookToLedger` on a legitimate settlement | **Corrected 2026-08-20 (#6055) — no activity-level authorization exists; see Residual risk 2.** No policy gate mediates activity dispatch, and no `compensation=true` context is ever evaluated — the word `compensation` appeared nowhere in the policy file that this row cited. The residual constraints are structural, not authorization: only the seven methods registered on the worker are dispatchable, and `reverseBookToLedger` is not implemented — it throws a non-retryable failure and records `LEDGER_REVERSAL_UNSUPPORTED` (#6037), so it moves no money whoever invokes it. Ordering (that a compensation runs only after its forward leg) is a property of `SettlementWorkflowImpl`'s saga, which registers each compensation after the corresponding forward activity returns — it is not enforced by any external policy. |
| E2 | Service account token used to submit arbitrary workflows | Temporal namespace ACL restricts task queue submission to settlement-service service account (SPIFFE `spiffe://openbank/ns/openbank-settlement/sa/settlement-service`) |

---

## Residual risks

0. **Persistence is now DB-backed (was an in-memory stub).** `SettlementRepositoryImpl` previously
   stored settlements in a `ConcurrentHashMap`; it is now a hibernate-reactive Panache repository on
   the `settlements` table. Settlement state survives restarts and is auditable. The real
   balance/ledger adapters landed earlier (ADR-0101 #1522), so a settlement originated via
   `POST /api/v1/settlements` with Temporal enabled does move real money end-to-end. **The
   origination endpoint is the new highest-value attack surface** — keep its role gate + OPA action
   tight, and never expose it without authentication.

1. ~~**OPA policy for `settlement.create` (origination) not yet written.**~~ **Closed** (ADR-0034
   Phase 5, issue #266). `settlement_rest_ext.rego` now grants `operator-settlement-write` for
   HUMAN ROLE_OPERATOR/ROLE_ADMIN on `settlement.create`; there is deliberately NO SERVICE/M2M allow
   rule — a fleet audit found no in-repo caller ever invokes `POST /api/v1/settlements` as a
   service-to-service action (no rest-client config anywhere in the repo targets it, and the
   NetworkPolicy ingress-allow-list only admits admin-ui, which forwards the operator's own bearer
   token). `AUTHZ_ENFORCE=true` is now set on the settlement Rollout; the OPA sidecar is deployed.
   `@RolesAllowed(SERVICE, OPERATOR, ADMIN)` remains the coarse outer gate (unchanged, pre-existing),
   so a SERVICE-token caller would still pass RBAC but is denied by OPA (deny-by-default, no
   matching `allowed_reasons`) — if a genuine M2M caller for this action is ever verified, add a
   narrow `service-settlement-m2m` rule the way `service-domestic-payment-m2m` / `service-sca-m2m`
   do it, not a blanket SERVICE allow.

2. **OPEN — there is no activity-level authorization on the settlement worker, and this entry was
   wrongly marked Closed (#6055).** The previous text ("`settlement_activity.rego` exists and is bundled
   (`settlement-opa-bundle.yaml`), so `OpaActivityInterceptor` has a real policy to evaluate") was false in
   all three of its parts, and every part was measured before this correction:

   - **No interceptor.** `OpaActivityInterceptor` occurs in no Kotlin source anywhere in the repository.
     `openbank-libs-temporal` contains only `TemporalClientProducer` and `TemporalConfig`; the
     "OPA activity interceptor" listed in ADR-0101's P0 row was never built. `SettlementWorkerRegistrar`
     registers workflow and activity implementations and installs no interceptor.
   - **Not bundled.** `settlement-opa-bundle.yaml` carries exactly `rest.rego`,
     `settlement_rest_ext.rego`, `agents.rego`, `agents-data.yaml`, `rules-data.yaml` and
     `manifest.json` — the generator (`gen-settlement-opa-bundle.sh`) never reads the file. Materialising
     the ConfigMap into the sidecar's directory layout and evaluating it confirms this from the outside:
     `data.openbank.settlement` resolves to `{}`, i.e. the package is not in the deployed bundle at all.
     Controls in the same run: `settlement.create` for a HUMAN `ROLE_OPERATOR` allows with reason
     `operator-settlement-write`, and the same action for an ANONYMOUS principal denies — so the probe
     was live and the empty result is absence, not a broken query.
   - **Not queried, and it did not say what E1 said.** The service's only OPA query path is
     `/v1/data/openbank/rest/allow` (`application.yaml`), which cannot reach an activity package. And the
     policy's `allow` was a single membership test of `input.activity` against a fixed set in which
     `reverseBookToLedger` was an unconditional member: evaluated directly, `reverseBookToLedger` with
     `compensation: false` returned `true`. It could not have enforced E1 even if something had loaded it.

   **Decision: the control is not being built, and the orphan policy file is deleted rather than left
   reading as coverage.** The rationale is that the gate as specified would add no security property the
   service does not already have. The Temporal SDK dispatches only registered activity types, and the
   policy's allowed set was exactly the seven methods the worker registers — so the membership test
   restated the registration and could never deny anything reachable. The threat S1 actually describes (a
   spoofed or compromised Temporal frontend) is a transport-authentication problem: a task forged by such
   a peer carries a legitimate activity name, so no name-based policy distinguishes it. The genuinely
   security-relevant constraint in E1 — that a compensation may run only after its forward leg — is a saga
   state invariant belonging in `SettlementWorkflowImpl`, not in an external stateless policy that cannot
   see the workflow's history. `settlement_activity.rego` was the only `src/main/resources/opa/` file in
   the fleet; every other service's policy lives in its bundle generator, so it was an orphan by
   convention as well as by wiring.

   **What remains open, and is tracked rather than closed here:** transport authentication on the
   worker↔Temporal-frontend edge (S1's other clause, unbuilt fleet-wide — the shared client configures no
   SSL context; filed as #6066), and the ledger-reversal/maker-checker questions raised by
   #6037's `LEDGER_REVERSAL_UNSUPPORTED` path (numbering of residual risks is in flux while #6048 is
   open, so this cites the issue rather than an index). This entry stays OPEN until the S1 edge
   is decided. It is deliberately **not** re-closed by this change: nothing was built here, only a false
   claim withdrawn.

3. **Temporal is now the SOLE orchestrator (issue #1917, ADR-0120 Phase 6).** The
   `openbank.temporal.enabled` dispatch gate is removed and the in-process legacy saga
   (`legacySettle`) is deleted. This closes a compensation gap: the legacy path flipped a mid-flight
   failure straight to `REJECTED` **without reversing an already-moved debit/credit**, whereas
   `SettlementWorkflow` runs `reverseBookToLedger → reverseCredit → reverseDebit` before rejecting.
   **Correction (#6037):** that last sentence was true only of the ordering. Until #6037 all three
   compensation activities were stubs, so the Temporal path unwound exactly as much money as the
   legacy path it replaced — none — while recording that it had. The gap is closed for the two
   balance movements as of #6037; the ledger half remains open, as risk 5 below.
   Flip pre-conditions are verified: Temporal server healthy, `openbank-settlement` namespace
   registered, `settlement_activity.rego` present (risk 2). Worker registration is gated on
   `openbank.settlement.worker.enabled` (default true; false in `%test`). **Cutover risk:** with no
   fallback path, a settlement cannot be processed if the Temporal worker is not registered or the
   frontend is unreachable — a sandbox canary must confirm the worker registers and a real settlement
   drives `PENDING → BOOKED` before merge, and the deterministic simulation (ADR-0100/0115) stays green.

5. **A settlement that fails after `bookToLedger` leaves the GL entry standing (issues #6037, #6410).**
   `reverseBookToLedger` still does not reverse anything, and now **establishes what the general
   ledger actually holds** before saying so. Until #6410 it could not run at all: its compensation
   was registered only after `bookToLedger` RETURNED, and `bookToLedger` is the last forward step,
   so nothing could fail afterwards to trigger it. What made it dead also made the exposure real —
   `bookToLedger` posts the journal and *then* writes `BOOKED`, so a failure of the second half
   left a GL entry standing while the settlement unwound both balance movements and wrote
   `REJECTED`, with nothing in the row, the alerts or the audit trail recording it. The
   compensation is now registered **before** the activity runs, and reports one of three
   outcomes from a read of `GET /api/v1/journals/transaction/{settlementId}`:
   `LEDGER_REVERSAL_UNSUPPORTED` (a journal confirmed to exist — the GL owes a correcting entry,
   non-retryable), `LEDGER_NOT_POSTED` (the ledger holds nothing, so no obligation and no
   failure), `LEDGER_STATE_UNKNOWN` (the lookup itself failed — retryable, and explicitly not
   rounded to either neighbour).

   Two of the three blockers to an automatic reversal stand and remain **decisions this service
   cannot take**: (a) `reverse` is a `rules.yaml: four_eyes.verbs` verb, so `ledger.reverse`
   carries `four_eyes_required`, computed from the action name alone with no awareness of the
   caller — the guardrail on that list states that adding an automated caller to a four-eyes verb
   pauses the automation indistinguishably from the human path it gates, and a failed saga posting
   its own GL reversal is close to what dual control exists to prevent; (b) the endpoint answers
   409 when the entry's fiscal year is ATTESTED, and correcting forward in the open period is a
   *different posting* from a reversal. The third blocker cited in #6037 — "no journal id is
   retained" — **does not hold**: `SettlementJournalFactory` posts with
   `transactionId = settlementId`, so the settlement id is the handle, and that is what the new
   read uses.

   **No new trust boundary.** The lookup is read-only, goes to a counterparty settlement already
   calls (`ledger-port`/`LedgerRestClient`, same `OidcClientRequestReactiveFilter` client-credentials
   identity), and adds no new egress destination. It does inherit the existing authz exposure
   rather than introduce one: ledger's `GET /journals/transaction/{id}` is `@Authorize(action =
   "ledger.read")`, which the shared M2M identity reaches only through `matrix-allows`
   (`ROLE_OPERATOR`) — and the deployed gitops realm grants `service-account-openbank-services`
   only `ROLE_API`. That is the same "advisory: would DENY, masked by `AUTHZ_ENFORCE=false`"
   state `ledger.create` is already in (issue #750), one action wider, and its failure mode is
   the safe one: a denied lookup yields `LEDGER_STATE_UNKNOWN`, which is retryable and
   non-terminal, not a false clean-ledger claim. **Operational consequence:** a settlement whose
   booking landed and then failed unwinds both balance movements and needs a manual correcting
   entry in the general ledger; it is visible as a `LEDGER_REVERSAL_UNSUPPORTED` row, an ERROR log
   line, an age series behind `SettlementStuckAfterCompensation`, and is announced at boot by
   `SettlementCompensationCapabilities`.

6. **A reversal can be legitimately refused and the money stays moved (issue #6037).**
   balance-service enforces `booked - amount >= overdraftFloor` on every debit, so if the payee has
   already moved the credited funds out, `reverseCredit` is refused with 422 and no retry resolves
   it. The row records `REVERSAL_FAILED` and the audit event carries `AuditResult.FAILURE`.
   Recovering those funds is a collections/dispute process, not an API call — this is a real
   property of the world, and the design records it rather than smoothing it into a success.

   Recording it is not the same as seeing it, and for a time it was only recorded:
   `SettlementStrandedGauge` published a **hand-kept** list of non-terminal statuses written before
   #6037, so `REVERSAL_FAILED` and `LEDGER_REVERSAL_UNSUPPORTED` had no age series at all and
   neither `SettlementStrandedMidSaga` nor `SettlementStuckAfterCompensation` could fire for them —
   the two states meaning *the money did not come back* were the two nothing could observe. The
   list is now derived from `SettlementStatus`, `LEDGER_REVERSAL_UNSUPPORTED` joins the
   `SettlementStuckAfterCompensation` warning, and `REVERSAL_FAILED` has its own **critical**
   `SettlementReversalFailed` rule — separated because the other rule's premise ("funds are safe,
   only the record is wrong") is false here.

   Nor was it enough to publish the state: `SettlementWorkflowImpl` called `rejectSettlement`
   unconditionally after the compensation loop, so the row was overwritten to `REJECTED` within
   seconds — a terminal status asserting a clean unwind while funds were outstanding, and a row
   the age gauge never saw. `REJECTED` is now written **only when every compensation succeeded**
   (#6286); a settlement whose compensation was refused rests in `REVERSAL_FAILED`, non-terminal
   and alerting, until the collections/dispute path resolves it. The residual risk that remains is
   that this resolution is an operator action with no workflow behind it, so the alert stays lit
   for as long as the obligation does — deliberately.

7. **A debit applied by balance-service but not observed by settlement-service is not compensated
   (pre-existing, not addressed by #6037).** `SettlementWorkflowImpl` registers the `reverseDebit`
   compensation only *after* `debitPayer` returns, so a debit that balance-service applied while the
   response was lost — or that succeeded before the subsequent status update failed — leaves money
   moved with no compensation registered. The idempotent `referenceId` means a retry does not
   double-debit, and the row is left non-terminal (visible to the `SettlementStuckAfterCompensation`
   alert in #6036), but no automatic unwind occurs. Closing this needs the compensation registered
   before the call, which changes the saga's shape.

4. **2-approval gate** — money-path rule requires 2 approvals. This PR has 1 (automated review).
   Second approval from a human committer required before merge per rules.yaml.

5. **Both outbound money-path edges were pointed at unresolvable hostnames for the life of the
   service (#3931).** The Rollout carried no `BALANCE_SERVICE_URL` / `LEDGER_SERVICE_URL`, so the
   debit, credit and ledger-book adapters (`BalanceDebitAdapter`, `BalanceCreditAdapter`,
   `LedgerBookAdapter`) used `application.yaml`'s defaults `http://openbank-balance-service:8080`
   and `http://openbank-ledger-service:8080`. No Service of either name is declared in any
   namespace, and the ports were wrong for the real Services too (`balance-service:8103` in
   `balances`, `ledger-service:8101` in `ledger`). **This is an availability, not a confidentiality
   or integrity, finding**: the trust boundary itself did not move — the same two edges to the same
   two services, over the same NetworkPolicy (`payments` was already permitted to both) — the
   requests simply never left the pod. It does not change any STRIDE row above; every mitigation
   listed for S2/T1/R2 applies unchanged once the calls actually arrive.

   Worth recording as a residual risk because of *how it survived*: no test layer in this repo can
   observe a hostname (the unit tests stub both ports, an IT serves localhost, a consumer pact
   answers whatever path the client asks for), and the failure mode of a settlement whose debit
   activity cannot connect is a Temporal retry loop, not a visible integrity breach. The
   `incluster-hostname-resolution` gate is the only control that can see it, and it is enforced as
   of #3931. Config is now the fleet shape: localhost dev default in `application.yaml`, real URL
   from the workload env in gitops.

---

## DORA / PSD2 / PCI alignment

- **DORA Art. 11** — Temporal workflow history = reconstructable execution trace for every settlement.
- **DORA Art. 17** — DST (ADR-0100) can replay the workflow deterministically for ICT testing evidence.
- **PSD2 Art. 5(3)** — payment authentication context preserved across any Temporal restart.
- **PCI DSS Req. 10** — activity history + `openbank-libs/audit` hash chain = tamper-evident audit log.

---

## References

- ADR-0030 (threat model policy)
- ADR-0034 (OPA unified authz) — applies to this service at the **REST** layer only
  (`settlement.create`). The `OpaActivityInterceptor` this line used to name does not exist (#6055).
- ADR-0101 (Temporal durable execution — this migration)
- Settlement money-bug (2026-06-19, root cause: missing intermediate-state timeout in hand-rolled saga)

## Change log

- **2026-12-26** — **Operator approvals compare persons (#15724, ADR-0374).** V8 adds the nullable
  `maker_person_id` and `decided_by_person_id` to `settlement_operator_approvals`; both come from the verified
  token. **STRIDE-E:** a checker who is the maker's person on another account is refused with 403 under the
  same row lock as the account comparison, and a table CHECK repeats it. The account comparison always
  applies as well. Residual risk: a side whose token has no person id is compared by account and counted as
  `decided_without_person`; correct assignment of the id is an identity-administration control.
  **STRIDE-I:** two pseudonymous staff ids per approval, kept and deleted with the row, 1826 days
  after it expires (`openbank.settlement.approval-retention-days`); they are neither logged nor returned by
  the API, and the approval event does not carry them. Rollback:
  an abort during the canary returns to the earlier image; after the full rollout, roll forward. Going back
  then is an emergency step that needs the owner's approval. In both cases keep
  `QUARKUS_FLYWAY_IGNORE_FUTURE_MIGRATIONS=true`, the nullable columns and the check.

- **2026-11-11** — **Four-eyes ENFORCED on `settlement.create` (`AUTHZ_FOUR_EYES_ENFORCE=true`, #15748).**
  The slice-10 maker-checker flow (#10041) shipped with the flag off, so every origination still
  ran on one operator (`required_not_enforced`). The Rollout now sets it: an operator's
  `POST /api/v1/settlements` answers 202 with an `approvalId` bound to the exact instruction, a
  DIFFERENT operator decides it in the admin-ui `/approvals/settlement` workbench, and the maker's
  identical retry with `X-Approval-Id` consumes it once (PostgresApprovalStore, V6).
  **STRIDE-E/R:** closes the single-operator origination path. **No machine path is paused:**
  `operator-settlement-write` excludes every `service-account-*`, the approval actions are vetoed
  for them, and no service declares a settlement rest-client (the Temporal workflow never re-enters
  over REST). **Usability residual:** admin-ui has no origination form, so the maker's retry is an
  API call carrying the header; that is the path operators already use to originate. The journey
  is covered over real HTTP + PostgreSQL + the generated OPA bundle by `SettlementFourEyesFlowIT`.
  Rollback: set the env to `"false"` and add a dated `rules.yaml: four_eyes_enforcement.allowlist`
  entry, or the `four-eyes-enforce-deployed` gate fails.

- **2026-11-10** — **Deployed datasource password has no baked-in fallback (ADR-0007/0017).** `quarkus.datasource.password` defaulted to a literal when `QUARKUS_DATASOURCE_PASSWORD` was absent, so a pod whose `settlement-service-db-app` Secret failed to mount would boot and attempt the database with a credential present in the image and in this public repo. The deployed default is now the fleet sentinel, which no database accepts, so the failure is an authentication error at boot instead of a silent fallback; the local-only value moved to a `"%dev,test"` profile. Spoofing / information disclosure: removes a credential from the image. No endpoint, caller or privilege changed.

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `settlement_outbox` would have kept every SENT row, payload included, indefinitely. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; the repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched, and nothing in this service reads SENT rows. Information disclosure: shrinks the window in which a database read exposes past settlement-event payloads. No new endpoint, caller or privilege. Since slice 10 (#10041) this outbox also carries `SETTLEMENT_OPERATOR_APPROVAL_CHANGED`, the maker-checker evidence that outlives a purged approval row; its retained copy is audit-service's tamper-evident chain, which consumes `openbank.settlement.events` and keeps each entry 10 years (`retention_until`), so purging the delivered outbox row after 7 days removes a buffer, not the evidence.

- **2026-10-03** — **Read-only settlement status query (#10041).** `GET /api/v1/settlements/{id}`
  returns the persisted settlement (stable v1 status vocabulary, `recoveryRequired` for an
  uncertain balance movement, amount as exact decimal text) with `Cache-Control: no-store`. It
  calls only the repository lookup and never starts, resumes or retries a workflow. **STRIDE-E/I:**
  `@RolesAllowed(OPERATOR, ADMIN)` plus OPA `settlement.read`, which the shared `operator-read-any`
  reason already grants to a HUMAN operator or admin, so no settlement rego changed. That reason
  also admits a `service-account-*` principal holding ROLE_OPERATOR (verified by `opa eval` against
  the deployed bundle), and an extra allow rule cannot narrow it, so the resource refuses any
  `service-account-*` principal itself with 403 (`SettlementStatusQueryIT`, falsified by disabling
  the check). A malformed or non-canonical id is 400, an unknown one 404; neither confirms a
  timed-out origination had no effect. The admin-ui BFF (`settlements:view` = OPERATOR, ADMIN)
  forwards only the session bearer, validates identity and shape, suppresses upstream error bodies
  and sets `no-store`. Residual risk: settlement and account UUIDs are disclosed to operators who
  can already read accounts.

- **2026-10-03** — **Durable operator approvals for settlement origination (#10041 slice 10).**
  `settlement.create` joins rules.yaml `four_eyes.actions`; with `AUTHZ_FOUR_EYES_ENFORCE=true`
  (default false, fleet convention) an operator's `POST /api/v1/settlements` is parked with 202 and
  a PENDING row in `settlement_operator_approvals` (V6), bound to the exact instruction by the
  shared request fingerprint (#11675), until a DIFFERENT operator decides it at
  `/api/v1/settlements/approvals`; the identical retry with `X-Approval-Id` executes once.
  **STRIDE-E/T:** a checker cannot approve their own request (store-enforced, and a DB CHECK
  `decided_by <> maker_id`); an approval cannot execute a different payer, payee, amount, currency
  or idempotency key (fingerprint mismatch re-parks); validation moved into the request DTO so a
  malformed instruction is refused at deserialisation, before it can park or consume an approval.
  **STRIDE-R:** every transition commits with a `SETTLEMENT_OPERATOR_APPROVAL_CHANGED` outbox
  event (maker, checker, claim, fingerprint) — the retained evidence once the row is purged after
  `openbank.settlement.approval-retention-days` (1826) past expiry. `settlement_outbox` therefore
  carries two aggregate types: the settlement FK is kept for state events through a generated
  `settlement_ref` column, approval events have no FK by design. **STRIDE-I/E (least privilege):**
  `settlement_rest_ext.rego` vetoes every `service-account-*` principal on `settlement.approval.*`
  and excludes them from `operator-settlement-write`; both realm M2M clients carry ROLE_OPERATOR and
  are classified HUMAN, and no M2M caller exists (verified by `opa eval` against the regenerated
  bundle: must-DENY for both service accounts, must-ALLOW for a human operator). Residual risk: the
  approval TTL (24 h) is the interceptor default; with four-eyes enforcement off the gate records
  `required_not_enforced` and proceeds, exactly as before this change. Rollback: set
  `AUTHZ_FOUR_EYES_ENFORCE=false`; keep the table and its outbox evidence.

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

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing balance and ledger REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or settlement-control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.

- **2026-08-20** (#6055) — **S1, E1 and residual risk 2 credited an OPA activity-authorization control
  that has never existed, and risk 2 was signed off as Closed on it.** `OpaActivityInterceptor` is in no
  Kotlin source; the policy file the entry cited was in no bundle ConfigMap, was reachable from no query
  path, and did not contain the `compensation` term E1 attributed to it. Measured by materialising
  `settlement-opa-bundle.yaml` into the sidecar layout and evaluating it — `data.openbank.settlement` is
  `{}`, against a must-ALLOW and a must-DENY control on `settlement.create` in the same run. Same shape as
  #3921's service-mesh correction on S2 in this very document: a mitigation cell naming a mechanism that
  was never deployed here. Risk 2 is **re-opened**, not rewritten to match the absent code; the orphan
  `settlement_activity.rego`, which does not exist in the tree today, was deleted; S1's mTLS clause is corrected too, since verifying the row
  surfaced that the shared `TemporalClientProducer` configures no SSL context anywhere in the fleet — that
  half is filed as #6066 rather than resolved here.

- **2026-08-20** (#6037) — **The compensation path did not reverse money.** `reverseDebit`,
  `reverseCredit` and `reverseBookToLedger` wrote a status row, logged
  `"stub: wire reversal to balance-service"`, and reported success; no call reached balance-service
  or ledger-service. R2 above named this exact threat and listed the stub as its mitigation, and
  residual risk 3 credited the Temporal migration with closing a compensation gap it had not closed.
  T1's stated idempotency key (`workflowRunId + activityId`) was also not the one the code sends,
  and would not have worked if it were — it changes per run. Both rows and risk 3 are corrected
  above; risks 5-7 are added for what remains open. Reachability was measured before deciding
  urgency: the live sandbox `settlements` table held **zero rows** with `n_tup_ins = 0` and no
  statistics reset, so the compensation path has never run there and no money is currently
  unreturned. The defect was pre-deployment, not an incident.

- **2026-08-16** (#3921) — S2's mitigation was corrected and the outbound OIDC client was
  configured for the first time; both belong together. The prior text credited "Service mesh mTLS
  (SPIFFE identity)" for the debit/credit/ledger port calls — no service mesh is deployed anywhere
  in this platform, so that line described a control that does not exist. The real mechanism is
  `quarkus.oidc-client` client-credentials on each `OidcClientRequest*Filter`-backed REST client,
  and `application.yaml` had **no `quarkus.oidc-client` block at all** — only `quarkus.oidc`
  (inbound; validates tokens arriving at settlement-service). So the actual state before this fix
  was neither mesh mTLS nor OIDC: every settlement→balance and settlement→ledger call left with no
  `Authorization` header, and the callee's 401 (not 403 — no token to be missing a role) was the
  only signal. Fixed by adding the block with `auth-server-url:
  ${QUARKUS_OIDC_AUTH_SERVER_URL:http://localhost:8080/realms/openbank}`, the same variable the
  inbound block already reads and the deployed workload already sets — no gitops change needed.
  **No new trust boundary**: this restores the M2M identity the ports were always meant to
  present, on the existing edges, against the existing confidential client. Enforced fleet-wide by
  `check-oidc-client-configured.py` (six services fixed; ledger and settlement money-path).

- **2026-09-13** (#8673) — the `balance-port` response binding was narrowed, and the edge it sits on
  is unchanged. `BalanceResponse` bound `availableBalance` and `currentBalance` as non-nullable
  `BigDecimal`; neither name has ever been on the wire, because `BalanceResource.credit/debit`
  serialises the domain `Balance` (`bookedAmount`, `availableAmount`, `reservedAmount`,
  `pendingAmount`). A missing non-nullable Kotlin property is a deserialisation failure, so **every
  real credit and debit failed on the way back — after the money had moved**, and the workflow saw
  a failed activity for a movement that had in fact been applied.

  Threat-model consequence, stated precisely because the failure looks worse than it is: the money
  movement itself was never at risk of duplication. The reference-id idempotency in T1 is what made
  the Temporal retry of a "failed" debit a no-op at balance-service (`applied = false`), so the
  realised harm was a settlement stalling and entering compensation, not a double debit. This is
  the same lesson as R2 one layer out — a status that disagrees with what the counterparty actually
  did.

  **No new trust boundary.** The two fields are removed rather than renamed: nothing in
  settlement-service reads a balance off this response, Jackson ignores the unknown remainder, and
  the request side, the destination, the OIDC client-credentials identity and the idempotency keys
  are all untouched. The binding is strictly narrower than before, so the client now depends on two
  fields (`accountId`, `currency`) instead of four.

  Why no test caught it: the WireMock stub's body was copied from settlement's own DTO and the
  adapter unit tests construct `BalanceResponse` in Kotlin, so both sides of every assertion came
  from the same wrong shape. The stub now carries balance-service's real wire shape, and with the
  old DTO against it `SettlementReversalIT` fails 3 of 7 with `value failed for JSON property
  availableBalance` — the production failure, reproduced in CI.

- **2026-09-21** — **Own machine identity for the settlement journal and balance legs (#10486 batch 2).** `LedgerRestClient` and `BalanceRestClient` now mint their bearer from the NAMED oidc-client `m2m`, Keycloak client `openbank-settlement` (`ROLE_API` only). ledger-service grants it `ledger.create` plus `ledger.read` (`service-settlement-ledger-post` — the read is `LedgerJournalLookupAdapter`'s already-posted check on the same interface) and never `ledger.reverse`; balance-service grants it `balance.debit` + `balance.credit` (`service-settlement-balance-move`) and never a hold. **STRIDE-S:** a new credential. Its secret is generated by Keycloak in the live realm, stored by the owner's provisioning script at Vault KV `keycloak/settlement-service` (`client_secret`), projected by the `settlement-service-m2m-oidc` ExternalSecret and never seen by the repo; the env ref is `optional: false`, so an unseeded entry blocks the new pod loudly (CreateContainerConfigError) rather than calling with an empty credential. Compromise of this secret reaches only `ledger.create`, `ledger.read`, `balance.debit` and `balance.credit`, against the shared secret's 54 money-path writes. **Repudiation improves:** the upstream's OPA decision reason and principal now name this service instead of "some caller on the shared client". The service's other rest-clients stay on the shared `openbank-services` client until their own edges migrate (asserted by `M2mOidcClientIdentityWiringTest`). Rollback: revert the commit (the clients return to the shared token).

## Unacknowledged forward movement

A failed debit/credit activity does not prove that its remote write rolled back. Lost responses
or a failed local state write can follow a committed movement. New workflow histories record
`BALANCE_STATE_UNKNOWN` after such a failure and defer all counter-movements and rejection.
The status remains non-terminal, is exported by the stranded gauge and has a critical alert.

Residual risk: recovery requires reconciliation and an approved correction; there is no atomic
cancel-or-reverse API yet. Old workflow histories retain their original command sequence for
replay compatibility. A caller must not interpret the creation response as completed settlement.

## Ledger-only settlement protocol

A settlement must not directly debit/credit balance and then post the same sub-account journal:
`AccountBookedChanged` projects that journal into balance and would apply the transfer again.
New `LEDGER_PROJECTION` rows use a distinct Temporal workflow type: reserve the complete payer
amount with the settlement ID as reference, then post the ledger journal. Balance projection owns
the booked movement and atomic consumption of that cover. The ledger response must confirm both
`POSTED` and the expected transaction ID. A transport success alone is insufficient.

The protocol is immutable per row. The origination flag defaults off; toggling it does not migrate
existing rows or change old Temporal histories. A lost reservation reply records
`BALANCE_STATE_UNKNOWN`; a lost journal reply records `LEDGER_STATE_UNKNOWN`. Neither releases
cover or issues an automatic counter-movement. A late uncertainty write cannot overwrite a
confirmed `BOOKED` row. A confirmed journal may still await asynchronous balance projection.

Residual risks: unknown outcomes require reconciliation, existing legacy histories retain their
old behavior, and historic double application is not repaired automatically. Production activation
requires the hold and journal calls to work with enforced authorization and required four-eyes
approval; this change grants no exemption and does not prove that approval workflow. General audit
publisher durability is a separate release requirement. See the rollout note in
`docs/runbooks/settlement-ledger-projection.md`.


## Durable state audit producer

`SettlementRepositoryImpl` locks the aggregate before checking a transition and persists its
`SettlementAuditWriter` event in the same transaction. An outbox failure rolls back the state;
suppressed late or repeated writes produce no fictional transition. The row's immutable event ID
survives dispatcher retries. `SettlementOutboxRepositoryImpl` claims with SKIP LOCKED and recovers
stale leases; `KafkaSettlementOutboxEventPublisher` waits for broker acknowledgement. Delivery is
at least once and may reorder across dispatchers. Consumer deduplication remains mandatory.

The new Kafka trust boundary grants settlement-service Write/Describe only on its state topic
and audit-service Read/Describe. Certificate projection and broker-network access use the existing
mTLS deployment mechanism. `SettlementAuditBacklogGauge` includes every non-SENT status, including
exhausted retries; workflow liveness monitors the collector. Broker acceptance does not prove
that the audit service stored the record. See the settlement audit recovery runbook.

Old writers must drain before relying on full transition coverage. Existing state history cannot
be reconstructed as contemporaneous evidence. Initiating-person attribution and durable synthetic
origin are not supplied by this state event; actorType SERVICE must not be interpreted as either.
Tests use isolated infrastructure and test security, and do not prove production OPA decisions,
certificate issuance, broker high availability or retention capacity.

## Ledger-projection worker loss and retry timing

Each newly scheduled ledger-projection activity has a one-minute attempt deadline within the
existing two-hour total deadline and five-attempt cap. A crashed worker no longer consumes the
entire total budget before Temporal can retry. This changes liveness, not authorization or the
meaning of a successful posting. A timeout may overlap a slow original request, so retries must
retain the same settlement, hold reference and journal idempotency key. Never compensate or
release cover based only on timeout. Already scheduled activities keep their recorded deadlines;
legacy saga timing is unchanged.

## Ledger-projection reservation identity

The settlement named M2M client now additionally receives `balance.hold` through
`service-settlement-balance-cover`. The grant requires the exact settlement service principal
and the validated user/service-account principal type. This is necessary for payer-cover
reservation before journal posting; the former debit/credit-only grant rejected that first step.
Legacy debit/credit grants remain for existing workflow histories. No `balance.holdRelease`,
initialization, overdraft, reconciliation or approval-decision permission is added. A compromised
settlement credential can reserve funds as well as perform its existing legacy movements; it
cannot directly release cover when a journal outcome is uncertain. Ledger projection remains
the owner of reservation consumption.

Policy tests assert reservation admission, deny other balance actions and unrelated principals,
and reject the wrong principal type. They do not prove token issuance or the full distributed
workflow. Roll back this grant only after disabling new ledger-projection originations and
draining their workflows; otherwise the cover step will be denied again.

## Approval maker provenance (#11588)

The operator approval REST read now exposes the maker kind stored with each approval. The trust
boundary is authenticated maker identity → approval creation → PostgreSQL record → read-only
response. The reader must return the stored kind, not infer it from a display name or maker ID;
records predating this field remain `UNKNOWN`. A forged actor-looking display name must not become
evidence that an agent or service account made the request.

This field is contextual evidence for the checker, not a new permission. The existing policy gate,
distinct maker/checker identity check, and approval status transitions remain authoritative. The
additive migration defaults older rows to `UNKNOWN` and should be retained on application rollback
so historical approval evidence is not discarded. Local integration tests cover persistence and
decision transitions; they do not establish live token issuance or sandbox end-to-end behavior.

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.


## 2026-12-10 — ADR-0355 candidate worker recovery

A Ready candidate pod with no server-side workflow or activity poller is unavailable for payment execution. A reviewed pod-template recovery annotation creates a replacement candidate process with the same immutable image digest and build identity. It changes no selector, endpoint, credential, network edge, schema, routing, dispatch or API Rollout state, and leaves the legacy worker untouched. Acceptance requires both candidate pollers before any separately authorized ramp; otherwise routing remains unchanged. Residual risk: the SDK reconnect root cause remains unconfirmed, so replacement is bounded recovery rather than a claimed permanent reconnect fix.

## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For settlement-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied settlement references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-18 — Factoring egress names the shared payments namespace

The new egress policy of `factoring-service` names the `payments` namespace, but only for the
`transaction-service` pods on 8443. It opens no path to this service, whose own ingress policy is unchanged.

## 2026-12-23 — A refused payee credit reverses the debit (#19363)

balance-service now refuses a direct credit when the payee's published standing says `mayCredit` is false. Settlement maps that 422 `ACCOUNT_NOT_CREDITABLE` to a non-retryable activity failure. The workflow reverses the payer debit and rejects the settlement. That reversal credits `settlement-debit-reversal-<id>` for the same amount and currency after `settlement-debit-<id>` landed, so a later standing refusal on the payer cannot block the refund. It does not record `BALANCE_STATE_UNKNOWN`, because the refusal is answered before the credit is applied. A timeout or an unreadable standing stays on the existing unknown-outcome path. No new caller, endpoint, credential, or privilege: the credit still uses the existing balance client.

## 2026-12-19 — Activity continuations stay on the safe Vert.x context (#18759)

- **Denial of service / tampering:** after a balance or ledger answer that completed on another thread, a
  settlement activity could resume off its Vert.x context, and the status write that followed was refused.
  The money had then moved, or a reversal had been refused, and the row did not say so. Continuations now
  return to the context, so the same attempt records the outcome. The current REST clients did not trigger
  this in tests, because their own context accepts the write; the change removes the dependence on that.
- Unchanged: every movement keeps its reference id, so a retried activity is deduplicated by that
  reference and moves the money once. A cancelled reversal is retried and is no longer recorded as failed.
  No new caller, endpoint, credential or privilege.

### Retained transaction workers (#20857)

Both retained transaction deployments in `transaction-temporal-workers.yaml`
set `AUTHZ_FOUR_EYES_NATIVE`. An older worker image might ignore that setting.
Before routing work, verify enforcement on the actual revision and keep the
service's own checks for settlement journal postings independent of transaction review.
Verify that retrying an approved transaction leaves a single journal effect per settlement reference.
The worker setting changes neither this service's ingress nor its grants.
