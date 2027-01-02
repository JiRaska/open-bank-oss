<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — billing-service

- **Status:** Lightweight STRIDE/DFD (ADR-0030 D2). Money-path bounded context. Phase 2c/2c-ii
  (persistence, transactional outbox, ledger posting, scheduled trigger), phase 2d (DST invariant,
  now wired to a seeded scenario) and phase 2e (fee reversal/refund) have landed against the
  target design this model already described. Real-environment (sandbox) e2e verification and the
  four-eyes enforcement flip remain outstanding before production go-live.
- **Related:** ADR-0143 (fee posting design), ADR-0138 (waiver engine), ADR-0039 (ledger golden
  source), ADR-0133 (audit chain), ADR-0100 (DST).

## 1. Scope & purpose

billing-service assesses a customer account's product fees for a billing cycle and posts the
chargeable ones to the ledger as balanced journals. It reads (not owns) account/balance context
and product fee definitions; it owns the `AssessedFee` record and the posting intent. It moves
money (debits the customer, credits fee income), so it is a money-path service.

## 2. Data flow (DFD)

1. Trigger: `POST /api/v1/fees/post` (operator/system-initiated) or the scheduled
   `BillingCycleScheduler` sweep → `BillingCycleService.assessAndPost(cycle, account, currency)`.
2. Reads: account-service + balance-service → `FeeContext` (balance, turnover, segment, currency);
   product-catalog → billable fee definitions.
3. Evaluates each fee with the shared `WaiverEvaluator` (openbank-libs).
4. Persists `billing_cycle_assessment` + one `assessed_fee` row per fee, and appends one
   `billing_outbox` row per chargeable (non-waived, non-zero) fee — **in the same transaction**
   (`BillingAssessmentRepositoryImpl.persistWithPostingIntent`).
5. `BillingOutboxDispatcher` → `LedgerOutboxEventPublisher` → ledger `POST /api/v1/journals`
   (DEBIT customer fee-receivable GL, `subAccountId = accountId` / CREDIT fee-income GL), keyed
   `fee-{cycleId}-{accountId}-{feeId}-{currency}`. On success the fee is marked `POSTED` with the
   ledger's journal id; a terminal (DEAD) outbox row marks it `FAILED` instead.
6. **Reversal (phase 2e):** Trigger: `POST /api/v1/fees/reverse?idempotencyKey=...` (operator,
   four-eyes) → `FeeReversalService.reverse`. Looks up the `AssessedFee` by its charge
   idempotency key; if `POSTED`, atomically flips it to `REVERSAL_PENDING` and appends a
   `billing_outbox` row (`billing.fee.reversal-intent.v1`) in the SAME transaction
   (`BillingAssessmentRepositoryImpl.persistReversalIntent`, mirrors step 4's atomicity). The same
   `BillingOutboxDispatcher`/`LedgerOutboxEventPublisher` dispatch this row too (dispatched on
   `eventType`), calling `LedgerPostingAdapter.postReversal` → ledger `POST /api/v1/journals`
   (CREDIT fee-receivable / DEBIT fee-income — the exact reverse), keyed
   `fee-reversal-{cycleId}-{accountId}-{feeId}-{currency}` (distinct from the charge's key). On
   success the fee is marked `REVERSED` with the reversal journal id.
7. **Annual fee-summary (ADR-0248, PAD Art. 5 push duty):** Trigger: `AnnualFeeSummaryScheduler`
   (disabled by default, `openbank.billing.annual-fee-summary.scheduler.enabled=false`) → pages
   account-service's fleet-wide `GET /api/v1/accounts/active` (reuses the existing
   `BillableAccountDiscoveryPort` trust boundary) → for each account,
   `AnnualFeeSummaryService.publishForAccount` reads `account-service GET /api/v1/accounts/{id}`
   a SECOND way (`AccountPartyLookupPort`, new — resolves `partyId`, the same existing endpoint
   `RestAccountContextPort` already calls for `productId`) and reads `assessed_fee` rows
   (`postedFeesForAccount`, POSTED-only, in-year) to build an `AnnualFeeSummary`. Appends a
   `billing_outbox` row (`billing.annual-fee-summary.ready`) with a durable
   `(accountId, year)` issuance key (`billing_annual_fee_summary_issuance`) reserved in the same
   database transaction (`appendAnnualFeeSummaryEvent`). This repository stays exempt from SENT
   outbox purge until that key is deployed and historical coverage is confirmed. The event is
   dispatched by the SAME `BillingOutboxDispatcher` →
   `LedgerOutboxEventPublisher`, which routes this `eventType` to a **new Kafka producer**
   (`billing-events-out` → topic `openbank.billing.fee.event`) instead of the ledger REST call —
   billing-service's first Kafka publisher; document-service consumes it to render the PAD Art. 5
   annual statement of fees. `interestRate` is always `null` (no source for it anywhere in
   billing-service's domain, a documented gap, not fabricated data).

Trust boundaries: every inbound/outbound hop is service↔service over mTLS with OIDC bearer tokens,
EXCEPT the new outbound Kafka publish in step 7, which is a message-broker boundary (mTLS to the
Kafka cluster per `mp.messaging.connector.smallrye-kafka` config, not OIDC) — billing-service's
first departure from "every trust boundary here is OIDC+mTLS REST".

## 3. Authn/Authz

- Service-to-service: OIDC client-credentials + mTLS (including the ledger posting call itself).
- The posting endpoint (`POST /api/v1/fees/post`) carries `@Authorize(action = "billing.post")`
  and is subject to the four-eyes `post` verb (`rules.yaml: four_eyes`); maker ≠ checker (enforced
  transparently by `AuthorizeInterceptor` + a Redis-backed `ApprovalStore`, ADR-0155);
  `postedBy` is bound to the JWT `sub` (`SecurityIdentity.principal.name`).
- The reversal endpoint (`POST /api/v1/fees/reverse`, phase 2e) carries
  `@Authorize(action = "billing.reverse")` and is subject to the four-eyes `reverse` verb — already
  a registered `rules.yaml: four_eyes.verbs` entry, so this reuses the identical
  `AuthorizeInterceptor` + `ApprovalStore` infrastructure as `billing.post`, decided via the SAME
  `PATCH /api/v1/fees/approvals/{id}` endpoint; `reversedBy` is likewise bound to the JWT `sub`.
  Deliberately does **not** call ledger-service's own `POST /journals/{id}/reverse` (itself
  four-eyes gated at `ledger.reverse`, on the ledger's own principal) — a service-to-service OIDC
  client-credentials caller has no human "checker" distinct from the "maker" service account, so
  that second gate could never be decided and would orphan a `PendingApproval` forever. Billing
  posts its own compensating journal via the plain `POST /journals` contract instead, keeping the
  single human dual-control point at billing's own `billing.reverse` gate.
- **Deviation from the ADR's literal text, intentional:** ADR-0143 step 4 says
  `@Authorize(action = "ledger.post")`. The actual action is `billing.post` — `rest.rego`'s
  `money_path_scopes` derives the four-eyes scope from `rules.yaml: money_path_services` by
  stripping `openbank-`/`-service` (`openbank-billing-service` → `billing`), and billing has no
  `money_path_action_prefixes` override, so only an action literally prefixed `billing.` can ever
  match `four_eyes_required`. `ledger.post` would silently evaluate against **ledger's** scope (a
  different service) and never flag four-eyes on this endpoint — the opposite of the ADR's intent.
  See `openbank-libs/governance/policies/rest.rego` (`money_path_scopes`).
- `authz.four-eyes.enforce` stays `false` by default (same deliberate, separate rollout every
  other money-path service in the fleet makes, e.g. sepa-payment) — OPA already computes
  `four_eyes_required` correctly for `billing.post`; flipping enforcement on is a runbook-gated
  follow-up, not bundled with this change.

## 4. STRIDE

- **Spoofing** — only authenticated callers; service identity via OIDC + mTLS. A forged assessment
  trigger cannot post without passing the four-eyes `post` authorization.
- **Tampering** — `AssessedFee` and outbox rows are append-only; journals are immutable in the
  ledger; the audit chain (ADR-0133) is tamper-evident.
- **Repudiation** — every assessment and posting emits an audit record; `postedBy` is captured.
- **Information disclosure** — `FeeContext` (balance/segment) is processed transiently and not
  re-persisted beyond the audit record, with ONE bounded exception since ADR-0352 phase 3: the
  product-IR shadow freezes the account's balance, monthly turnover, pocket balance and segment in
  `billing_product_shadow_input`, committed with the assessment, so the comparator can re-decide the
  same facts later. They are erased (set to NULL) when the IR actually re-decides the input, leaving
  only the outcome; a row stuck PENDING keeps them until it completes or exhausts its retries, and a
  row completed as not comparable (`NO_IR`, `VERIFICATION_DISABLED`, `VERIFICATION_FAILED`, ...) keeps
  them so it can be compared once the cause is fixed. Each scheduler run, even with the comparator
  disabled, erases all nine frozen facts on eligible rows older than
  `openbank.billing.product-shadow.fact-retention` (default `P30D`), capped at
  `max-batches-per-run × batch-size` rows. Locked rows and rows under a live claim are skipped.
  Backlog, live claims, scheduler downtime or failures can delay physical erasure beyond the
  configured age and one scheduler interval. DONE keeps its outcome; an eligible non-DONE row is
  closed as `FACTS_EXPIRED`. No automatic re-drive exists. The comparator's
  metrics carry consumer, product code, rule id and a reason only, never an account, amount or
  balance. Transport is TLS; reads are OPA-authorized.
- **Tampering (product IR, ADR-0352 phase 3)** — the shadow evaluates a revision's IR only after the
  libs-runtime `PinnedRevisionLoader` has re-derived its canonical hash and verified the publish-path
  signature; an unsigned, mis-signed or edited copy is counted `not_comparable{reason="verification_failed"}`
  and never compared. Verification defaults to `disabled` (nothing compared, counted as such); `hmac`
  is refused at boot in a production launch; `openbao` uses a Transit role holding `verify` only, so
  billing can never sign. The local copy table `billing_product_revision_ir` is immutable by trigger.
  The shadow posts nothing and changes no legacy decision. Under the phase 3 switch
  (`decision-mode: ir`) the same verified copy DECIDES the charge, through the same loader and the
  same fee mapping; deny by default, every refusal (failed or disabled verification, catalog or
  verifier outage, evaluation error, or any on the manual endpoint) fails the
  assessment unpersisted and is retried by the next run, so a forged or unverifiable revision can
  never permanently withhold a fee; only a cause fixed by the pinned state (an unmapped fee, a
  revision with no IR, an input the pin cannot supply, a zero on a non-waivable fee) is a counted skip (`PRODUCT_IR_<reason>`). Nothing ever falls
  back to the waiver engine, so such a revision cannot change an amount either. `ir` with verification `disabled` refuses to boot.
- **Denial of service** — assessment is idempotent and bounded per cycle; a redrive replays to the
  same ledger journal rather than amplifying. **Availability (self-inflicted):** a transient DB blip
  can poison the reactive pg pool, and Quarkus leaves every pool self-heal lever off by default, so
  the pool has no way to purge dead connections and wedges the service until a pod restart. The
  datasource readiness probe does not catch this — it is a connectivity check (`SELECT 1` on a fresh
  connection) that stays green while a reachable DB's pooled connections are dead, so the service
  keeps receiving traffic it cannot serve, invisibly. Mitigated by `idle-timeout`/`max-lifetime`/
  `max-size` on the reactive pool (bounds any wedge to `max-lifetime`) plus a 5xx-while-Ready alert
  independent of the health probe (`BillingServerErrorsWhileHealthy`). Fleet follow-up: #1682.
- **Elevation of privilege** — no customer-facing write path; only operator/system principals,
  RBAC via OIDC scopes + OPA.

### Money-path specific threats (ADR-0143)

- **Double-charge / replay** → business-natural idempotency key
  `fee-{cycleId}-{accountId}-{feeId}-{currency}` (the `feeId` dimension stops several fees on one
  account/cycle/currency collapsing to one key and under-charging) + ledger idempotency store.
  DST invariant: *Σ fees assessed == Σ fee journals posted* per cycle/account/fee/currency.
- **Charge-on-uncertainty** → the waiver engine charges only on evaluable conditions; the billing
  service **skips and flags** (never charges) when `FeeContext` cannot be resolved.
- **Unbalanced / wrong-direction journal** → the builder always emits a balanced
  DEBIT(customer GL, subAccount=account)/CREDIT(fee-income GL) pair; the ledger rejects unbalanced
  journals; DST invariant *Σ debit == Σ credit*.
- **Currency mismatch** (no FX in phase 2) → a rule whose threshold currency ≠ account currency
  fails closed in `WaiverEvaluator`; cross-currency charging is out of scope.
- **Wrongly-charged fee with no remediation path** (phase 2e) → `POST /api/v1/fees/reverse` posts
  a compensating journal under the four-eyes `reverse` verb, so a waiver-evaluation bug or bad
  `FeeContext` that slipped through as a charge is remediable without a manual ledger edit.
- **Double-reversal / reversal replay** → the reversal has its OWN idempotency key
  (`fee-reversal-{cycleId}-{accountId}-{feeId}-{currency}`, distinct from the charge's key) so it
  can never collapse into a charge replay; `FeeReversalService.reverse` is itself idempotent —
  reversing an already-`REVERSAL_PENDING`/`REVERSED` fee returns the existing fee unchanged
  instead of posting a second compensating journal.
- **Reversing a fee that was never charged** → `FeeReversalService` fails cleanly (404 "no
  assessed fee with that idempotencyKey", or 409 "fee exists but was never POSTED — nothing to
  reverse") rather than fabricating a compensating journal against nothing, or against a
  waived/still-pending/failed fee that never moved money in the first place.
- **Unvalidated input reaching persistence as a 500, and one currency stored under two
  spellings** → the fee endpoints validated only blankness, so the column definitions in
  `V1__init_billing.sql` (`currency CHAR(3)`, `cycle_id`/`account_id VARCHAR(64)`) were the only
  thing asserting the shape of caller input; Postgres' rejection is unmapped, so a client error
  surfaced as a 500 (found by the authenticated fuzz run, #3038). Two consequences beyond the
  status code: the error class leaked that the failure came from the database, and a currency
  differing only in case would have been a *distinct* value in both the column and the
  `(cycleId, accountId, currency)` idempotency key — a second assessment of the same fee under a
  second spelling, which the double-charge control above does not catch because the keys differ.
  Both endpoints now parse currency through `CurrencyCode` (validating + case-normalising) and
  bound the ids at the column width before anything is persisted.

## 5. Residual risks / assumptions

- Monthly turnover is derived from the ledger projection (not a first-class read port); projection
  lag is a correctness assumption to be reconciled.
- Fee reversal/refund is **not** in the initial charge path (milestone 2e) and is required before
  any production go-live.
- **Account discovery (2026-07-10):** `BillingCycleScheduler`'s batch can now be autonomously
  discovered from account-service's fleet-wide `GET /api/v1/accounts/active`
  (`BillableAccountDiscoveryPort` → the existing billing→account-service trust boundary and OIDC
  M2M client — no new boundary, a second read on an established one). Because a discovered sweep
  charges EVERY active account, it is double-gated: `openbank.billing.scheduler.enabled` AND
  `openbank.billing.scheduler.discovery-enabled` (both default `false`); a configured
  `account-ids` CSV always wins as a deliberate manual override. A failed page read aborts the
  sweep (fail-closed, logged) — never a silently partial batch; the monthly re-run is idempotent
  per (cycleId, accountId, currency). Residual: a compromised account-service response could
  inflate the batch — bounded by assessment idempotency and by every charge still resolving its
  own account/product context fail-closed before any posting.
- `authz.four-eyes.enforce=false` by default (see §3): until an operator flips it on for this
  service, `billing.post` is authorized (single principal) but not yet dual-controlled in
  practice — OPA computing `four_eyes_required` correctly is necessary but not sufficient without
  the enforce flag; tracked as a go-live gate, not a code gap.
- The DST fee-conservation invariant (`billing-fee-conservation`, ADR-0143 phase 2d,
  `openbank-simulation`) is now wired to a seeded `FeeBillingScenario`
  (`SimulationRunner.runSeed`) that drives assess → post → (a seeded fraction) reverse traffic
  through `World.billingFees` and a real `JournalEntry` posting every step — confirmed
  non-vacuous by deliberately breaking the posting leg and observing the invariant fail, then
  reverting. The full 300-seed happy-path sweep (`DstSimulationTest`) is green with the scenario
  wired in.
- **None of phase 2c/2c-ii/2d/2e has been deployed to or verified in a real environment
  (sandbox) yet.** All verification so far is unit/integration-level (Testcontainers Postgres +
  Redis) and the DST harness (pure-JVM, in-memory). Sandbox e2e verification of a charged, a
  waived, and a reversed fee all reconciling to the ledger is a required go-live gate.
- **Annual fee-summary (ADR-0248, scheduler-disabled, now credentialed but still
  sandbox-unverified):** the scheduler is disabled by default
  (`openbank.billing.annual-fee-summary.scheduler.enabled=false`) for the same reason the
  discovered cycle sweep is double-gated — an accidental fire publishes a real PAD Art. 5 push-duty
  event per active account, with no cheap way to retract it once document-service's consumer has
  acted. Residual risks distinct from the charge path above:
  - This is billing-service's **first outbound Kafka publish** — a new class of trust boundary
    (message broker, not OIDC+mTLS REST) that nothing else in this service's data flow uses. The
    boundary was *designed* 2026-08-07 (ADR-0248) but its runtime identity was never provisioned —
    the Deployment carried no `KAFKA_*` env vars, `KafkaUser`, or cert `Secret` at all, so
    `application.yaml`'s config had nowhere to connect (readiness probe: reactive-messaging channel
    `DOWN`, `Connection to node -1 (localhost/127.0.0.1:9092) could not be established`). Closed
    2026-08-19 (see change log) by provisioning the `billing-service` `KafkaUser` (Write+Describe on
    `openbank.billing.fee.event` only) and the matching mTLS cert projection. **This gap did not
    cause the 2 `billing.fee.post-intent.v1` rows dead-lettered in #4701** — that event type is
    dispatched via `LedgerOutboxEventPublisher.publishCharge`, a REST call to ledger-service that
    never touches this Kafka channel at all; #4701's actual cause was malformed JSON from
    unescaped fee names (fixed separately, #5642). The scheduler itself is still off, so this
    channel carries no live traffic yet.
    Delivery is at-least-once (standard outbox semantics); document-service's consumer is
    responsible for its own idempotent handling of `(accountId, year)` — billing guarantees one
    durable issuance reservation per key using a database unique constraint and writes that
    reservation with the outbox row in one transaction. The reservation survives SENT-row purge,
    so concurrent schedulers, delayed reruns, and post-retention reruns cannot append another
    trigger. V8 backfills retained events and aborts on malformed or duplicate historical keys.
    Kafka itself can still redeliver the one event; downstream idempotency remains required.
  - `interestRate` is **always `null`** — billing-service has no source for a debit/credit
    interest rate anywhere in its domain. A downstream consumer that silently treats `null` as
    `0.00` rather than "unknown" would misrepresent the PAD Art. 5 document; this is a data-gap
    risk for the consuming side (document-service), not something billing-service can close
    itself, and is called out explicitly so it is not missed at integration time.
  - `AnnualFeeSummaryLine.category` currently reuses the fee's display `name` — there is no PAD
    Annex II taxonomy mapping in this service yet (ADR-0248's own open item). Not a security risk,
    but a correctness/compliance one worth tracking alongside the interest-rate gap: the rendered
    document should not go to production before that mapping (and legal review of it) lands.
  - `AccountPartyLookupPort` reads the SAME account-service endpoint
    (`GET /api/v1/accounts/{id}`) `RestAccountContextPort` already calls, over the SAME existing
    OIDC M2M trust boundary — no new inbound/outbound relationship, just a second field
    (`partyId`) read off an already-trusted response.

## 6. Change log

- **2026-12-23** — **Billing SENT retention is no longer exempt (#12187).** The durable `(accountId, year)` issuance key is deployed, so the shared `OutboxSentRetentionJob` may purge old billing SENT rows. A rerun after the purge still appends one annual-summary event. The issuance table stays for the life of the database. No endpoint, caller or privilege changes.

- **2026-10-23** — **Product-IR shadow comparator** (ADR-0352 phase 3, billing first; shadow only, no switch). Each non-skipped assessment queues its frozen inputs and legacy decision in `billing_product_shadow_input` in the same transaction (V11); an asynchronous scheduler re-decides them with the signed IR of the account's pinned revision (local immutable copy in `billing_product_revision_ir`, read from product-catalog once per revision, off the posting path) and records agreement per rule (`openbank_product_shadow_*`, alerts in `prometheus-rules-product-shadow.yaml`). New data: frozen account facts, erased on completion (see Information disclosure). New outbound call: product-catalog `GET /api/v2/revisions/{id}` from the comparator only, same client and identity as the existing revision read. New config: `openbank.billing.product-shadow.*`, verification `disabled` by default.

- **2026-10-03** — **Fleet SENT retention excludes billing pending #12311** (ADR-0329, #12187). The shared `OutboxSentRetentionJob` can purge other services, but `BillingOutboxRepositoryImpl.sentRetentionExempt=true` preserves billing's annual-summary rerun guard. `billing_outbox` SENT payloads therefore remain until a durable account/year issuance key is deployed. The exemption is paired with a reason in the enforced fleet gate; remove both only after the migration and real-DB purge/rerun tests in #12311 are merged. No billing endpoint, caller or privilege changes in this phase.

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

- **2026-09-25** — **Transport control tightened: OIDC TLS verification is `required` outside `%dev` (#10865).** `quarkus.oidc(-client).tls.verification: none` sat at the top level of `application.yaml`, so it applied to `%prod` too; inert while the in-cluster Keycloak leg is plain http, it would have skipped certificate and hostname validation of the token issuer / JWKS the moment that leg moved to https (Spoofing of the IdP). It now lives under `"%dev":` only, and gate `oidc-tls-verification-profile-scoped` keeps it there. The `${OIDC_TLS_VERIFICATION:...}` knob stays, but its default is now `required`.

- **2026-08-26** — The operator approval inbox gains a bounded, read-only
  `GET /api/v1/fees/approvals` edge. It returns pending approval workflow metadata
  (random id, action, resource id, maker id and creation time) only to human `ROLE_OPERATOR` or
  `ROLE_ADMIN` callers behind the existing OPA boundary. The billing policy explicitly vetoes
  every `service-account-*` identity for `billing.approval.read`; this includes edge and shared
  service principals that currently carry `ROLE_OPERATOR` and may be classified as `HUMAN`, so
  machine traffic cannot enumerate approval metadata.
  Results are capped at 200 and ordered
  oldest first; the endpoint cannot decide, post or reverse a fee. Existing maker/checker
  separation, one-time execution and 24-hour Redis TTL controls remain unchanged. **Risk class:**
  confidentiality of operator workflow metadata and bounded Redis read load; no new caller,
  service edge or money mutation. Rollback: remove the GET route and let the admin UI report this
  source unavailable; billing decisions and fee flows are unaffected.

- **2026-08-24** — Synthetic-journey taint now propagates over this service's existing internal REST clients through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or control bypass. It preserves the marker before a downstream persistence/event boundary; a fleet gate now requires every new client to choose propagation or a reasoned external boundary.

| Date | Change |
|---|---|
| 2026-08-19 | Operationalizes the 2026-08-07 entry below: `KafkaUser billing-service` (Write+Describe on `openbank.billing.fee.event` only, no incoming channels) + `ExternalSecret`-projected mTLS keystore/truststore + the matching `KAFKA_*` env vars on the Deployment (#4701 investigation). The trust boundary itself was already documented; nothing about its shape changed, only that it now has a live identity instead of falling through to `localhost:9092`. Does **not** address #4701's dead-lettered `billing.fee.post-intent.v1` rows — that path is REST-to-ledger, not Kafka; see the corrected §5 bullet and #5642. |
| 2026-08-07 | Trust-boundary change (ADR-0248, Refs #4109): new outbound Kafka publisher — billing-service's first — for the `billing.annual-fee-summary.ready` event (topic `openbank.billing.fee.event`, PAD Art. 5 annual statement of fees, consumed by document-service). New `AnnualFeeSummaryScheduler` (disabled by default), `AnnualFeeSummaryService` use case, and `AccountPartyLookupPort` (a second read of the already-trusted `account-service GET /api/v1/accounts/{id}` response, no new boundary). See §2 step 7 and the new §5 residual-risk bullet: `interestRate` is always `null` (no source in this service's domain) and `AnnualFeeSummaryLine.category` reuses the fee name pending the PAD Annex II taxonomy mapping ADR-0248 itself flags as an open item. |
| 2026-08-05 | Trust-boundary change (#3734): `operator-billing-write` now excludes `service-account-*` principals, and a new `prohibited` veto closes all three billing writes (`post`, `reverse`, `approval.decide`) to `service-account-openbank-edge` — the role_action_matrix grants all three to ROLE_OPERATOR and matrix-allows bypasses rule-level exclusions. Billing has no in-repo M2M caller at all (verified 2026-08-05: no edge URL, no backend REST client; account-service's billing-discovery read is INBOUND from billing), so no identity-scoped grant needed preserving. Ext moved from generator heredoc to standalone `billing_rest_ext.rego` with an 8-test opa suite. |

- 2026-06-29 — initial model for the phase-2b skeleton (ADR-0143).
- 2026-07-07 — phase 2c/2c-ii/2d landed: persistence, transactional outbox, ledger `@RestClient`
  posting, the scheduled cycle trigger, four-eyes `billing.post` (ApprovalStore-backed), and the
  `billing-fee-conservation` DST invariant. Documented the `billing.post` vs. the ADR's literal
  `ledger.post` action-name deviation (§3) and the account-discovery / four-eyes-enforcement /
  DST-scenario gaps (§5).
- 2026-07-08 — phase 2e landed: `POST /api/v1/fees/reverse` posts a compensating journal under
  the four-eyes `reverse` verb, reusing the existing `AuthorizeInterceptor`/`ApprovalStore`
  infrastructure; own idempotency key distinct from the charge's; idempotent re-reversal; clean
  404/409 failure modes. Phase 2d's DST invariant wired to a new seeded `FeeBillingScenario`
  (previously vacuous — confirmed and fixed, see §5). Updated the residual-risks list; removed the
  now-resolved DST-scenario gap and the phase-2e-not-built gap.
- 2026-07-10 — account discovery landed (issue #548 follow-up): the cycle sweep can page
  account-service's fleet-wide `GET /api/v1/accounts/active` via `BillableAccountDiscoveryPort`.
  No new trust boundary (same billing→account-service OIDC M2M client as the existing account
  read). Double-gated opt-in (`discovery-enabled` on top of `enabled`, both default off); CSV
  override wins; fail-closed page reads. Rewrote the §5 "no discovery port" residual accordingly.
- 2026-08-01 — input validation on `POST /api/v1/fees/assess` and `/fees/post` (#3038). No trust
  boundary change: same callers, same authn/authz, same downstream calls. The change is that
  caller input is now validated *before* persistence rather than by the schema, closing a 500 and
  the case-variant idempotency-key gap described in §4.
- **2026-09-21** — **Account reads move to the service's own machine identity (#10486 batch 5).** `AccountRestClient` (`GET /api/v1/accounts/active`, `GET /api/v1/accounts/{id}`) now mints its bearer from a NAMED oidc-client `m2m`, Keycloak client `openbank-billing` (`ROLE_API` only), instead of the shared `openbank-services` client. account-service grants it exactly `account.list` and `account.read` (`service-billing-account-read`). **STRIDE-S:** a new credential. Keycloak generates its secret in the live realm; the owner's provisioning script stores it at Vault KV `keycloak/billing-service` (`client_secret`); the `billing-service-m2m-oidc` ExternalSecret projects it, and the repo never sees it. The env ref is `optional: false`, so an unseeded entry blocks the new pod loudly. Compromise reaches only those two account reads. The fee-posting ledger client and the catalog and balance clients stay on the shared client until their own edges migrate (`M2mOidcClientIdentityWiringTest`). Rollback: revert the commit.

- **2026-09-27** — **ApprovalResource migrated onto ApprovalEndpointSupport (#10917/#11031/#11061),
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

- **2026-10-06** — **Annual fee-summary replay guard survives outbox retention (#12187).** A
  durable `(accountId, year)` issuance table with a unique key is backfilled from retained annual
  summary events and written atomically with each new outbox row. Duplicate historical keys fail
  migration closed. The record survives SENT-row purge; Kafka remains at-least-once and the
  document consumer still needs idempotency. Rollback must preserve the issuance table after
  publication; see the billing docs retention note.
- **2026-10-01** — **Balance read binds the field balance-service actually sends (#11650).**
  `BalanceDto` required a `currentBalance` that `GET /api/v1/balances/{accountId}/{currency}` has
  never serialised (it sends `Balance` verbatim: `bookedAmount`, `availableAmount`, …), so every
  read failed to bind, the adapter's `runCatching` reported "no balance", and `WaiverEvaluator`
  failed closed — every balance-conditioned waiver charged the fee. The DTO now binds
  `bookedAmount`. **No trust-boundary change:** same caller, same endpoint, same M2M client, same
  authn/authz; only the response field the client reads changes. **STRIDE-T/I:** none new — the
  read still fails closed on a missing or unbindable body. The edge is now pinned by a consumer
  pact replayed by balance-service's provider test, so the DTO cannot drift silently again.
  Rollback: revert the commit (restores the always-charge behaviour).

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-17** — **Fees priced from the account's PINNED catalog revision; fee legs name an accounting class (ADR-0341 D1-D3).** Billing no longer reads the product's "currently published" v1 fees. At an account's first assessment it resolves the product's published revision (`GET /api/v2/legacy-products/{productId}/published-revision`), pins its id in `billing_account_pin` (V9; `ON CONFLICT DO NOTHING`, written once, never updated), and every later assessment reads that revision by id (`GET /api/v2/revisions/{id}`), cached by revision id because a published revision is immutable (a DRAFT is never cached and never returned by the lookup). Fee amounts come from the revision's AMOUNT price components. The customer leg posts as the revision's `accountingClass`, the income leg as `FEE_INCOME_ACCOUNT`; the ledger resolves both (ledger `V32`), so `billing.ledger.gl.*` and its two hard-coded GL UUIDs are gone. **STRIDE-T (charging from the wrong terms):** a re-published product changes nothing for a pinned account until an explicit re-pin; `FeeAssessmentServiceTest` proves the pin wins over a newer publication. **STRIDE-T (wrong or guessed account):** a revision with no class, or none derivable, is a SKIP (`ACCOUNTING_CLASS_UNRESOLVED`), never a post to a default; an unmapped class is the ledger's 422. **STRIDE-R / double charge across the cutover:** a fee keeps its v1 id as `feeId` (recovered from the revision's embedded v1 document by recomputing the catalog's price-component code; `LegacyFeesTest` and the catalog's `BankV1FeeCodeVectorTest` pin the same literal vectors), so the idempotency key `fee-{cycle}-{account}-{feeId}-{currency}` of an already-billed fee is unchanged. **Residuals, both transitional and counted:** (1) lossless v1 projections carry no `accountingClass`; billing derives it from `productType` (`openbank.billing.accounting_class.derived`) until the catalog publishes them under a schema that has it; (2) outbox rows written before this release carry no class and post as the demand-deposit class, which maps to the same account they were written for (`openbank.billing.fee.post.legacy_payload`). The pin is resolved as the revision effective AT THE ACCOUNT'S OPENING (`openedAt` from account-service, `effectiveAt` on the catalog lookup), taken at first assessment until account-service records it (last adoption step); an account older than the catalog's first revision falls back to the current one, COUNTED (`openbank.billing.revision_pin.fallback_to_current`), and an account with no opening instant is a skip (`ACCOUNT_OPENING_UNKNOWN`). **STRIDE-T (silent under-charge):** a revision that declares fees but yields no usable component in the account's currency is a SKIP `FEE_COMPONENT_UNRESOLVED`, never a clean zero-fee assessment, and a component billing cannot price (a percentage fee, an amount with no currency) is dropped loudly (`openbank.billing.fee.component.dropped{reason}` plus a fixed-text WARN; operational logs omit revision and component values), so it can no longer shrink a bill unseen; every skip is counted (`openbank.billing.assessment.skipped{reason}`). **STRIDE-D / rollout order:** `openbank.billing.ledger.post-by-class` defaults to FALSE, which posts the explicit accounts the ledger has always accepted (2100 / 4003, as before) so deploying billing before the ledger carrying migration V32 cannot make the ledger refuse every fee; switch it on after that ledger is live, then delete the two ids (`LedgerPostingAdapterTest` covers both positions; no manifest sets a `BILLING_GL_FEE_*` override). **STRIDE-T (what counts as a fee):** the catalog's price component has no role field, so only the revision's legacy v1 fees (matched by price code) are billed; a minimum balance or limit is never charged, and a fee-coded component without an identity is dropped loudly. Each assessment that charges less because of a dropped component increments `openbank.billing.assessment.dropped_components`, so a persistent gap is alertable. A legacy fee the document declares but the revision has no price component for counts as dropped (`MISSING_PRICE_COMPONENT`). AMOUNT components with no fee identity (not a legacy fee, not fee-coded) are by decision not fees, consistent with #13230, and every assessment under such a revision increments `openbank.billing.assessment.no_fee_identity`. The rollout order and the no-config-rollback rule are in the 05-operations runbook. **STRIDE-R (failure reasons):** a pin-store failure (`REVISION_PIN_STORE_UNAVAILABLE`) and an unreadable embedded document (`LEGACY_DOCUMENT_UNREADABLE`) are distinct from `PRODUCT_CATALOG_UNREACHABLE`, and a cancelled coroutine is never turned into a skip. **STRIDE-T (guessed account):** only the deposit `productType`s (CURRENT, SAVINGS, TERM_DEPOSIT) derive a class; LOAN, MORTGAGE, CREDIT_CARD, OVERDRAFT, INVESTMENT and unknown types are the counted `ACCOUNTING_CLASS_UNRESOLVED` skip (no accounting guess) until their revision carries an explicit `accountingClass`. **Ledger accounts, measured:** `FeeJournalsUnchangedTest` proves a CZK fee charge and reversal land on exactly the accounts the previous release posted to (2100 / 4003), for every deposit class and for a pre-class outbox row. For any other currency there is nothing to be identical to: the ledger refuses a line whose currency is not its GL account's and both fixed accounts were CZK, so the previous release's EUR/USD/GBP fee journals were refused and never posted (the test pins that with the ledger's own rule). Now the debit leg lands on the currency's own control account (2101-2103) and the income leg, for which the chart has no account, fails as an explicit unmapped row; opening fee income in those currencies is a chart decision for a later reviewed ledger migration. `billing.ledger.gl.*` was never overridden in any manifest (no `BILLING_GL_FEE_*` env anywhere in the repo), so nothing else had to change. Edges: billing -> product-catalog (v2 reads, same M2M identity, consumer pact with literal paths replayed by the catalog provider test) and billing -> ledger (class-based legs, pact incl. 401). Rollback: revert; V9 is additive (drop `billing_account_pin` and the two `assessed_fee` columns).
- **2026-10-22** — **Non-CZK fees reach the ledger: per-currency fee income, shim restricted to CZK, unmapped currency is a counted skip (#13226).** Ledger `V34` opens 4004 EUR / 4005 USD / 4006 GBP (siblings of 4003) and maps `FEE_INCOME_ACCOUNT` to them, so the income leg of an EUR/USD/GBP fee resolves through the ADR-0341 class map to an account in the fee's own currency; nothing is converted (FX revaluation out of scope). The `post-by-class=false` rollout shim's two literal ids (2100/4003) are CZK accounts the ledger refuses for any other currency, so the shim now applies to CZK only and a non-CZK fee always posts by class. **STRIDE-T (wrong or guessed account):** billing still names no GL account for these legs; `FeeJournalsUnchangedTest` resolves every non-CZK charge and reversal, shim on and off, onto 2101-2103 / 4004-4006, checks each leg against the ledger's currency rule and that it balances, and parses V32 + V34 so billing's literal map cannot drift from what the ledger seeds; CZK stays byte-identical to the previous release. **STRIDE-D (wedged outbox):** a currency outside `FeeIncomeCurrencies` (CZK/EUR/USD/GBP) is refused before anything is pinned, read or written to the outbox, as `openbank.billing.assessment.skipped{reason=FEE_INCOME_CURRENCY_UNMAPPED}` -- never a zero charge and never a row that 422s forever. **Residual:** that set must change together with a ledger migration; `FeeJournalsUnchangedTest` asserts it equals the fee-income currencies parsed out of V32 + V34, so a one-sided edit fails the build (a later migration outside those two files is not parsed, and until billing's set is extended its currency is merely skipped, which is fail-closed). The pre-existing non-CZK backlog in the outbox is measured and replayed under four-eyes per `docs/runbooks/0030-billing-non-czk-fee-backlog.md`; nothing is replayed automatically. Rollback: revert billing (non-CZK returns to the 422 it always was); the ledger rollback is in V34's header.
- **2026-10-22** — **Billing charges only components the catalog calls a FEE (#13230).** The catalog's `PriceComponent` gains a closed, optional `role` (FEE, RATE, LIMIT, THRESHOLD; catalog openapi 2.7.0 -> 2.8.0, additive; DB CHECK in catalog `V15`; a FEE must be an AMOUNT, enforced in the kernel and the database). A component without a role serialises exactly as before, so no published revision's content hash or approval digest changes (`PriceRoleContentTest`). **STRIDE-T (charging a non-fee):** when any component of a revision carries a role, billing bills role FEE and nothing else -- a LIMIT, THRESHOLD or RATE is never billed even if its code looks like a v1 fee (`RestBillingAdaptersTest`); an AMOUNT with no role in such a revision is counted as unidentified (`openbank.billing.assessment.no_fee_identity`), never billed. A FEE billing cannot price (no currency, not an AMOUNT) is dropped loudly by reason, and a v1 fee the embedded document declares but no FEE component carries is dropped as `MISSING_PRICE_COMPONENT`, so the revision stays fee-bearing and a bill can never shrink to a clean zero. **STRIDE-R / double charge across the cutover:** the key is (cycle, account, feeId, currency), so when a revision embeds a v1 document a FEE is billed only if its code is a legacy-derived code, taking that v1 fee's id, name and waiver; a FEE with any other code in such a revision is dropped as `NOT_IN_LEGACY_DOCUMENT`, never billed under a fresh id. `RestBillingAdaptersTest` pins the key `fee-<cycle>-<account>-f1-CZK` as identical under a pre-role revision and the roled revision an account is re-pinned to mid-cycle. **Legacy:** a revision with no roles at all (every revision published before this change, immutable) keeps the legacy match against its embedded v1 fees exactly as before. Gain: a product defined only in the v2 kernel, with no v1 document, is now billable. Rollback: revert billing (v2-only products return to unbillable, which is safe); the catalog column is additive.
- **2026-10-23** — **Billing is a day-close participant (ADR-0342, #13167).** New outbound edge: `PUT /api/v1/ledger/accounting-days/{date}/participants/billing` to ledger-service, over the existing `ledger-service` base URL but on the NAMED oidc-client `m2m` (Keycloak `openbank-billing`, ROLE_API only, already used for the account reads) — not the shared `openbank-services` principal billing's journals still use, because binding the participant to a principal every service holds would let any of them report billing complete. The ledger authorizes it as `ledger.close.participate` for the participant `billing` only; that is billing's whole ledger grant on its own identity (no journal create, reverse or read). New table `billing_close_job_run` (V10): the cycle sweep records, under the Prague accounting day it billed for (the same date the `cycleId` derives from, so a sweep across midnight cannot file under the wrong day or month), accounts assessed plus, as a refusal, accounts that failed and a sweep aborted by a failed discovery page. A new hourly `BillingCloseParticipationScheduler` reports a due day only once that row exists AND no fee of the cycle is still `PENDING` in the outbox, so journals are never claimed before they are booked. **STRIDE-T/R:** the report is derived from billing's own rows, never caller input; a due cycle with no row, or with fees in flight, is not reported and the ledger holds the day. **Closed-day refusal (D4):** a fee the ledger answers with `409 ACCOUNTING_DAY_CLOSED` is marked `FAILED` at once (retrying cannot succeed) and counted (`openbank.billing.fee.post.closed_day_refusals`), and any `FAILED` fee makes the cycle's day REFUSED, never RAN; every other 409 still propagates to the outbox retry. Reasons carry fixed categories and counts only — no account, fee or exception text. **Cron zone:** the cycle `@Scheduled` now fires in Europe/Prague (it fired in the JVM zone, UTC in the pods), the zone the reporter evaluates it in: 03:00 on the 1st is now Prague time, an hour or two earlier in UTC, on the same day. **STRIDE-D:** a ledger outage only delays the report. The ledger keeps the check in `shadow`. Rollback: revert the application and the rego rule while preserving additive V10 run evidence.
- **2026-10-23** — **Review of #13709: missed-cycle catch-up, closed-day refusal alert and four-eyes re-bill.** (1) **Catch-up:** the cycle fires at one instant a month, so a pod down at that instant (a deploy on the 1st, or the move of the trigger to Europe/Prague) skipped the month. `BillingCycleScheduler.catchUp` (every 15m, 2m after boot) runs the sweep for the due day when the cron's latest firing is in the current month and no cycle run is recorded; idempotent by `cycleId` (assessments are unique per cycle, account, currency), one sweep at a time across both triggers, evidence filed under the due day. **STRIDE-T:** it can only re-run an idempotent cycle, never charge twice; an unreadable cron or evidence store skips the catch-up rather than firing. (2) **Alert:** `BillingFeeRefusedIntoClosedDay` on `closed_day_refusals` (any increase in 6h, summed over pods), promtool-tested with both a raw-counter and a single-pod sabotage turning the tests red. (3) **Recovery:** runbook 0033 re-bills a refused fee into the next open day under a NEW key recorded in `billing_fee_rebill` (V10: original key, new key, ticket, maker, checker; `CHECK (maker <> checker)`). The re-bill outbox row carries `rebillOf`, so the dispatcher posts under the new key and settles the ORIGINAL fee row; a closed-day refusal of the re-bill marks the original FAILED again and re-fires the alert. **STRIDE-R:** every re-bill is attributable to two named people and a ticket; the closed day itself is never reopened. Rollback: revert; V10 is additive.
- **2026-10-24** — **Final review of #13709: re-bill authorisation, case-insensitive four-eyes, overlap-guard scope.** (1) **STRIDE-T/E:** a `billing.fee.post-intent.v1` row carrying `rebillOf` settles the ORIGINAL fee with a journal posted under a new key. An outbox row is text, so a hand-written one could otherwise mark any fee POSTED. `LedgerOutboxEventPublisher` now checks `billing_fee_rebill` BEFORE posting: the row must bind exactly that new key to that original, and the original must be PENDING/FAILED with no journal. Otherwise the post is refused, `openbank.billing.fee.rebill.refused` is counted, and the row retries to DEAD. The store-less test constructor refuses every re-bill (fail closed). A unit test covers a forged row, and `BillingFeeRebillIT` checks the query against real Postgres. (2) **STRIDE-R:** the V10 four-eyes CHECK compares `lower(btrim(maker))` with `lower(btrim(checker))`, so case or padding cannot pass one person as two; the IT asserts it. (3) **Overlap guard:** the in-JVM `sweepInFlight` relies on billing running ONE replica (Deployment, `replicas: 1`). A rolling-update overlap costs duplicate work, never a double charge, because assessments are unique per (cycle, account, currency). A cluster advisory lock was rejected because it wraps its block in one transaction that the per-account transactions would join. Scaling past one replica must revisit this. Rollback: revert; V10 is additive.


Shadow comparison rejects mismatched IR/input currencies and ambiguous fee-code mappings as
unknown. When the recorded cycle has no explicit tag, counterfactual dispatch is supported only
for a unique unconditional ON_OPEN schedule registration of the same cadence, with no potential
opening Reject or duplicate producer. A schedule whose tag charges no fee, such as a monthly interest
capitalisation, does not compete with the fee schedule (#20316); two fee-charging tags on one cadence
stay unknown. This does not establish that the IR's own calendar fired.
Opening predicates are not reconstructed from today's balances; unsupported registrations and
historical facts stay unknown. These guards cannot change a legacy fee or grant posting authority.

Billing's shadow worker accepts only a full revision identity frozen with the original assessment
from its authoritative immutable catalog terms response. The worker's later copy is a separate
input, never the source of the expected pin. Missing historical identity stays unknown; malformed
optional metadata cannot suppress or alter a legacy charge. For copies carrying IR, signature and all five identity fields are verified before insertion
or one-time NULL identity metadata enrichment. V13 permits
only that metadata transition with every pre-existing immutable field unchanged; it still rejects
identity overwrite, IR/hash/signature mutation and deletion. No bare-hash signature fallback,
revision-number default, posting authority or deployment activation is introduced.

- **2026-10-24** — **Scheduled shadow fact cleanup (ADR-0352 phase 3 follow-up).** Not-comparable rows previously retained frozen facts without cleanup. Each `ProductShadowScheduler` run now erases all nine frozen facts on eligible rows older than `openbank.billing.product-shadow.fact-retention` (default `P30D`), even with the comparator disabled, capped at `max-batches-per-run × batch-size` rows. Locked rows and rows under a live claim are skipped. DONE keeps its outcome; an eligible non-DONE row is closed as `FACTS_EXPIRED`. **STRIDE-I:** backlog, live claims, scheduler downtime or failures can delay physical erasure beyond the configured age and one interval; this is not a strict wall-clock retention deadline. `ProductShadowPersistenceIT` covers eligibility, erasure and live-claim exclusion; scheduler tests cover batching. **Residual:** no automatic re-drive; retained facts alone do not re-queue a completed row. Rollback: revert; no schema change.

- **2026-11-04** — **Product-catalog read moves to this service's own M2M identity.** `ProductCatalogRestClient` (published-revision read) now authenticates with the named OIDC client `m2m` (`openbank-billing`, ROLE_API plus the narrow `catalog:read` scope) instead of the shared `openbank-services` principal. product-catalog admits it by name on `catalog.read` only (`service-named-catalog-read`); `catalog.list` and all writes stay closed. **STRIDE-S/E:** narrows the shared principal's reach and attributes catalog reads to this service. The edge, its payload and the credential source (this service's existing client secret) are unchanged. **Residual:** if the live client lacks `catalog:read`, the read is denied once product-catalog enforces authorization (it is advisory today). **Rollback:** revert.

- **2026-11-07** — **OpenBao TLS leg and dedicated identity for product-IR signing (ADR-0352, #15113).** New transport, no new authority: the OpenBao Transit leg moves from `http://…:8200` (never reachable, the client refuses http) to OpenBao's TLS-only listener `https://openbao.vault.svc:8203`, certificate from ClusterIssuer `openbank-ca`; the client trusts ONLY the PEM CA named by `openbank.billing.product-shadow.verification.openbao.ca-file` (a mounted `ca.crt`), not the JVM's public roots, so a public CA cannot vouch for the OpenBao endpoint (**S/T**, `OpenBaoTransportTrustTest` holds both the accept and the reject case). The workload now runs as a dedicated ServiceAccount `billing/billing-service`, and OpenBao's kubernetes-auth role `billing-ir-verify` binds to that SA and namespace only, 10-minute tokens, policy `product-ir-verify` (`update` on `transit/verify/product-ir-publish`, nothing else) — so another pod in the namespace cannot log in as this service (**E**). The Transit key is ed25519, non-exportable, no plaintext backup, deletion disallowed, and no workload policy can create, rotate or read it (**T/R**). The mode stays `disabled`; enabling it is a separate change. **Residual:** the TLS listener terminates in-pod and OpenBao re-reads its certificate only on restart or SIGHUP, which nothing sends today — `renewBefore 720h` renews the Secret, not the running listener, so a pod that outlives the 90-day certificate serves an expired one; a reload (or an expiry alert on the served certificate) is required before any consumer leaves mode `disabled`; OpenBao does not require a client certificate on 8203 — authentication is the kubernetes-auth token. Rollback: revert; the key is left in place (inert without the roles).

The close producer refreshes completed days in the configured recovery window and the current /
immediately preceding calendar month. Incomplete source work emits an attributable, retry-stable
REFUSED receipt, revoking an earlier RAN even before any new journal exists. Recent closed days
remain observable; later receipts invalidate monthly readiness and never rewrite at-close facts.
The wider bounded scan requires production-volume timing before activation.

- **2026-11-09 — Missing-job obligation review correction (#13167).** A missing run cannot be erased by disabling its scheduler after REFUSED: observed `(business_date, job)` obligations are insert-only and retained independently of real run receipts. The observation transaction reads the retained union and all legacy run keys before reporting. It creates no completion, journal, or new authorization. Run completion or an attributable ledger waiver is still required; never infer unobserved historical schedules. Rollback retains both evidence tables. Existing holds and shadow/off defaults remain.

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

## 2026-12-11 — Product-IR decision mode (ADR-0352 §9 phase 3 switch)

**Tampering / elevation.** `openbank.billing.product-ir.decision-mode` now accepts `ir` beside the
default `shadow`. Under `ir` a fee's amount and waiver come from the signature-verified IR of the
account's pinned revision (`IrFeeDecider`, sharing `VerifiedRevisionResolver` with the shadow), not
from the waiver engine. No new trust boundary: the same product-catalog read, the same local immutable
copy, the same OpenBao Transit `verify`-only role. The boot guard refuses `ir` without verification.
**Fail-closed:** an assessment the IR cannot decide is a counted skip, never a legacy charge; the
shadow keeps queueing the waiver engine's decision under `ir`, so divergence stays visible until the
legacy path is deleted. **Rollout:** the default is unchanged (`shadow`); setting `ir` in an
environment is a separate gitops change gated on a full cadence of zero divergence there (ADR-0352 §9).
**Integrity of a final skip.** A persisted IR skip withholds a fee for the whole cycle, so its cause
must be trustworthy. `NO_IR` is final only for an account pinned to a revision the assessment's own
terms read showed to have no IR, confirmed by the catalog's IR read of the same revision id. A frozen
pin naming an IR version and hash is never `NO_IR`: a "no IR" answer for it, or any disagreement
between the two reads, is `VERIFICATION_FAILED` and retried, so a faulty or tampered catalog answer cannot
permanently withhold fees. A balance-service outage is `BALANCE_UNAVAILABLE` and retried, never the
persisted `INPUT_UNKNOWN`. A product with a monthly fee and a monthly capitalisation is decided and can
be charged (#20316; it was refused before), from the balance frozen with the assessment: whether that
month's interest was already in it depends on job order, as it does for the legacy decision. A fee floor
with no captured balance is `INPUT_UNKNOWN`, never a charge of zero. For the balance, only balance-service's `BALANCE_ROW_ABSENT` 404 is an absent fact, a bare
or routing 404 is an outage. Products reading monthly turnover, pocket balance, segment or event and
balance history, or a posting predicate (no posting in a scheduled run; the evaluator would answer
false and silently skip or waive) (no billing read port yet) are refused up front as `FACT_UNSUPPORTED`, counted
separately for alerting. Blast radius: every account on such a product is withheld until manual
correction, so operators confirm no pinned revision reads these facts before enabling `ir`.
**Accepted residual risk.** The final `NO_IR` for an account pinned to an unmigrated revision rests
on two reads from the SAME catalog (the terms read and the IR read of that revision id); they are
consistent evidence, not independent evidence. A catalog fault that strips `behaviour` consistently
from both answers would persist `NO_IR` and withhold that revision's fees for the cycle. Accepted
because: every such skip is counted (`openbank_billing_assessment_skipped_total{reason="PRODUCT_IR_NO_IR"}`),
before `decision-mode: ir` is enabled in an environment the operator takes the catalog's revision
listing, confirms which revisions pinned by accounts carry no behaviour (no IR), and accepts that
those accounts' fees will be skipped; after enabling, the `PRODUCT_IR_NO_IR` skip count (decision
path only, so it cannot fire before) is the verification and must match that confirmed list; the
shadow's `input_unknown` is a non-specific signal only, not evidence about unmigrated pins; and a
withheld fee is recovered by a manual, reviewed correction. A revision pinned WITH an IR identity can never reach
`NO_IR`, so this does not reach migrated products.
Rollback: set `decision-mode` back to `shadow`; no schema change.


## ADR-0392 — Record-only fee and reversal transactions

A fee or reversal receipt and its record-only command commit together. The dispatcher uses the
named billing OIDC identity. The dedicated ledger route uses that identity and the ledger stamps the authenticated
journal submitter. Billing checks the returned origin and journal identity before queuing the
record-only command. The generic route carries no submitted origin. Transaction-service checks the journal, owner
and pocket facts before creating an idempotent transaction. The authenticated ledger determines
the synthetic classification. An unavailable provider delays statement reconciliation without
reversing an already-posted fee. Terminal record-only refusals stay visible as DEAD outbox rows
and retain the fee's posting status.

The switch defaults off and determines the route only when creating a charge intent.
Activation requires a separate reviewed grant for the dedicated ledger action and verified
mTLS paths. Reversal follows the original stored route and journal receipt. Existing generic
fees and queued generic intents retain the legacy route. Keep typed-capable consumers while
typed commands or fees that can still be reversed exist.

## 2026-12-18 — OpenBao listener certificate reload and TLS on 8200 (#18710 phase 2)

Closes the residual recorded for this service's OpenBao leg: OpenBao re-read its listener certificate only on
restart or SIGHUP, and nothing sent one, so a renewed Secret never reached the running listener. A `tls-reloader`
sidecar in the OpenBao pod now sends SIGHUP when the mounted certificate changes, and a blackbox probe measures
the certificate the listener actually serves on 8200 and 8203, with alerts before expiry, when it falls behind the
Secret, and when the measurement is missing (**D/S**: an expired listener certificate is a total outage of the leg
and would tempt an operator to skip verification). Both listeners now require TLS 1.3 and prefer the hybrid
X25519MLKEM768 group; the former plaintext 8200 listener is TLS as well (**I/T**). No new caller, route, role or
authority; this service's client, CA and port are unchanged. **Residual:** a reloader that stops working is caught
by the served-certificate alerts, not prevented; the operator reload is in runbook 0027. Rollback: revert and
restart the OpenBao pod.

### Independent review of a paused request (#20857)

The service admits ‘billing.post’, ‘billing.reverse’ on
`/api/v1/fees/approvals/{id}/review`. A stale page, a different domain,
a duplicate vote or a second staff login for the maker must not authorize a retry.
GET and PATCH use the existing checker role and domain authorization. The
review handler requires a human maker, verified person separation and a
strongly authenticated human checker. Compare the immutable action, creation
time and request fingerprint with the pending row before the atomic vote.
A vote cannot invoke the original handler. The maker must resubmit the exact
command under native policy. See the shared ReviewedApprovalsTest and the
Admin UI disposition tests. Audit references only, keeping evidence and staff
identifiers out of client logs. Rollout depends on the domain gate in #15748.
