# 05 — Operations

## Container image

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## Fee-assessment warnings

Warnings for unavailable revision terms, failed pin-store operations, failed catalog lookup, and
dropped fee components contain fixed text. They do not include account, product, cycle, revision,
exception details, or component counts. The bounded `openbank.billing.assessment.skipped` counter's
`reason` label identifies skip reasons recorded by that counter; it does not represent every
skipped assessment. `openbank.billing.assessment.dropped_components` counts assessments with one or more
dropped components; it does not count the components themselves. These aggregate counters do not
identify an individual assessment;
investigate affected records through authorized business data access, not operational logs.

## Which price components are billed (#13230)

A revision whose price components carry a catalog `role` is billed by role. Only `FEE` is charged; a `LIMIT`,
`THRESHOLD` or `RATE` never is. If the revision also embeds a v1 document, a `FEE` is billed only when its
code is one the v1 document derives, and it keeps that v1 fee's id. The idempotency key
(cycle, account, fee id, currency) therefore stays the same when an account is re-pinned mid-cycle, and
nothing is charged twice. A `FEE` with any other code is dropped and counted as
`openbank.billing.fee.component.dropped{reason=NOT_IN_LEGACY_DOCUMENT}`. A revision with no roles at all
is billed by the legacy match against its embedded v1 fees, exactly as before.

A dropped `NOT_IN_LEGACY_DOCUMENT` fee is never charged, so it is lost revenue on every assessment
under that revision. The `BillingFeeComponentNotBilledNotInLegacyDocument` alert (warning) fires on
it. The remedy is a new catalog revision: either add the fee to the v1 product so its code is derived,
or publish a revision without the embedded v1 document. Then re-pin the affected accounts. The steps
are in `docs/runbooks/0031-billing-fee-not-in-legacy-document.md`.

## Billing metric prefix migration

Seven billing counters now use the `openbank.billing.*` Micrometer prefix. The suffixes are
`assessment.no_fee_identity`, `assessment.dropped_components`, `assessment.skipped{reason}`,
`revision_pin.fallback_to_current`, `accounting_class.derived{source}`,
`fee.component.dropped{reason}`, and `fee.post.legacy_payload`. Prometheus exports these dot
names with underscores (and a counter suffix); update any external dashboards, recording rules,
and alerts to the new series before deploying this billing image. No reader of the seven old
series is tracked in this repository. Do not interpret a series-name change or counter reset as
proof that the underlying billing condition stopped occurring. The dropped-components assessment
counter increments once per affected assessment, not once per individual component.

Rollback of the billing image restores the old series names. Keep both selectors in external
queries during the cutover; remove the old selector only after verifying the new series on a
running billing instance. This metric change does not enable posting or alter fee decisions.

## Ledger accounting-class rollout (ADR-0341 D3)

Billing can post by accounting class (the ledger resolves the GL account) or with explicit GL accounts.
`openbank.billing.ledger.post-by-class` (env `OPENBANK_BILLING_LEDGER_POST_BY_CLASS`) chooses, and defaults to `false`, which keeps the explicit payload every ledger
understands.

Rollout order, always:

1. Deploy the ledger that carries migration `V32__accounting_class_gl_map.sql`, then confirm it serves
   `GET /api/v1/accounting-classes` (200).
2. Only then set `OPENBANK_BILLING_LEDGER_POST_BY_CLASS=true` for Billing and restart it. The flag is read at startup.

Deploying Billing before the ledger is safe while the flag is `false`.

With `false` a **CZK** fee's legs carry the accounts billing always posted (2100 / 4003). A non-CZK fee
always names a class and role, whatever the flag: the two literal accounts are CZK and the ledger refuses
them for any other currency (#13226). With `true` every fee names a class and role and the ledger map
decides. Fee income is booked in the fee's own currency on 4003 (CZK), 4004 (EUR), 4005 (USD) and
4006 (GBP), seeded by ledger `V34`, so deploy that ledger before this Billing release. A fee in any other
currency is not written to the outbox: it is counted as
`openbank_billing_assessment_skipped_total{reason="FEE_INCOME_CURRENCY_UNMAPPED"}`. To measure and replay
the non-CZK backlog that the old behaviour stranded, follow `docs/runbooks/0030-billing-non-czk-fee-backlog.md`.

**Rollback.** With the flag `true` the legs carry no account, so an older ledger (below `V32`) refuses
every line. There is no rollback by configuration alone: set `OPENBANK_BILLING_LEDGER_POST_BY_CLASS=false` and redeploy Billing FIRST,
and only then roll the ledger back. Rolling the ledger back first fails every posting until Billing is
redeployed.

## Product-IR shadow comparator (ADR-0352 phase 3)

`openbank.billing.product-ir.decision-mode` selects which path decides a fee. `shadow` (default): the legacy waiver engine decides and the shadow only measures. `ir`, the ADR-0352 §9 switch: the signature-verified IR of the account's pinned revision is the only decision path (`IrFeeDecider`). Where it cannot decide it is never billed on the legacy path, and the refusal splits by whether a rerun can change it. Deny by default: every cause a fix or a recovery can change (verifier or catalog unavailable, a resolution error, failed or disabled verification, an evaluation error) and any refusal on a manual `POST /fees/post` (no cadence: the IR cannot tell which schedule fired; the endpoint answers 422) FAIL the assessment unpersisted, counted as `openbank_billing_assessment_ir_refused_total{reason}`: the cycle reports the account as failed and the next run decides it again. Only a cause fixed by the account's pinned state (an unmapped fee, a pinned revision with no IR, an input the pinned assessment cannot supply, a zero on a non-waivable fee) is a persisted skip counted as `openbank_billing_assessment_skipped_total{reason="PRODUCT_IR_<reason>"}`, so it does not hold day-close; the reason says what to fix. A persisted skip is final for its cycle (a rerun replays it), so a fee it withheld because of a since-fixed defect is charged by a manual, reviewed correction, not by re-running the cycle. Under `ir` the manual endpoint therefore cannot charge a fee-bearing product: charge through the scheduled cycle. Under `ir` the first assessment of a revision not yet held locally reads it from product-catalog and verifies it, so a catalog or OpenBao outage refuses those assessments until it recovers. `ir` with verification `disabled` refuses to boot. A failed balance read (balance-service unreachable or erroring) is an outage, not a missing fact: it refuses as `PRODUCT_IR_BALANCE_UNAVAILABLE` and is retried; only balance-service's own `BALANCE_ROW_ABSENT` 404 (an account never posted to) is the persisted `PRODUCT_IR_INPUT_UNKNOWN` skip, because a rerun cannot produce that fact and retrying would hold day-close indefinitely; a bare or routing 404 is treated as the outage. Billing has no read port for monthly turnover, aggregate pocket balance, segment, or event and balance history (`noEvents`, `countEvents`, `sumEvents`, `balanceMin`), and a scheduled run has no posting (`postingComparison`), so a revision whose scheduled guards, fee waivers or interest bonus read any of them is refused up front as the persisted skip `PRODUCT_IR_FACT_UNSUPPORTED`, for every account on it, and counted on its own as `openbank_billing_assessment_ir_fact_unsupported_total`; any increase fires the `BillingProductIrFactUnsupported` warning (the counter moves only under `ir`, never in `shadow`). Blast radius: every account on such a product is withheld for the cycle until corrected manually, so before enabling `ir` the operator must confirm that no pinned revision reads these facts; such products must not run under `ir` until a read port exists. `PRODUCT_IR_NO_IR` is a final skip only for an account pinned to a revision whose terms read showed no IR and whose catalog IR read of the same revision id confirms it. An account whose frozen pin names an IR version and hash is never `NO_IR`: a "no IR" answer for it is `PRODUCT_IR_VERIFICATION_FAILED` and retried, as is any disagreement between the two reads. IR-decided assessments count `openbank_billing_assessment_ir_decided_total{product}`. Under `ir` the shadow keeps queueing the waiver engine's decision, so divergence stays measured until the legacy path is deleted. `ProductShadowScheduler` runs every `openbank.billing.product-shadow.every` (default 5 minutes, on by default) and re-decides committed assessments with the product IR of the account's pinned revision. It reads the IR and its signature from product-catalog once per revision and keeps a local immutable copy; in `shadow` mode the posting path never calls the catalog for it.

Signature verification is `openbank.billing.product-shadow.verification.mode`: `disabled` (default; nothing is compared and every IR-bearing input counts as `verification_disabled`), `openbao` (Transit `verify` on key `product-ir-publish`; billing's role must hold `verify` only) or `hmac` (dev and test only; a production launch with it refuses to boot). In `openbao` mode the client logs in with kubernetes-auth role `billing-ir-verify` (ServiceAccount `billing/billing-service`) and reaches the OpenBao transit endpoint over TLS, trusting only the private CA in the mounted `ca.crt` (`openbank.billing.product-shadow.verification.openbao.ca-file`). Provisioning: runbook 0027, *Product IR signing*.

Every IR `Post` is checked for money conservation before it is compared; an unbalanced one, or an evaluation the interpreter refuses, counts as `ir_evaluation_failed` and is never compared. Metrics: `openbank_product_shadow_inputs_total`, `openbank_product_shadow_compared_total{product,rule_id}`, `openbank_product_shadow_diverged_total{product,rule_id}` and `openbank_product_shadow_not_comparable_total{reason}`, all with `consumer="billing"`. Alerts: `ProductShadowStalled` (queued, none processed in 6 hours), `ProductShadowComparedNothing` (IR revisions met, none compared in 24 hours) and `ProductShadowDiverged`. Inputs that are all `no_ir` alert on nothing: those products are not migrated yet. In billing's shadow, however, an account pinned to an unmigrated revision is recorded as `input_unknown`, not `no_ir`: no IR identity is frozen for it, and the "pinned without IR" fact that makes the decision path answer `NO_IR` is not persisted in the shadow row. Read `input_unknown` in billing's shadow as possibly "not migrated", and note it is not excluded from `ProductShadowComparedNothing` the way `no_ir` is. Billing may switch to the IR only after divergence has been zero across a full cadence of every fee rule (ADR-0352 §9), by setting `decision-mode: ir` in that environment's gitops; the default stays `shadow`.

A missing balance is never substituted for a measured zero when a scheduled trigger depends on balance. Such a fee records `input_unknown` in the not-comparable counter and `INPUT_UNKNOWN` as the queue outcome, without increasing compared or divergence counters. Fees whose trigger does not need balance remain comparable.

A billing cycle fires fee schedules only. When a cadence has fee-charging tags, only those are candidates, so monthly interest capitalisation next to a monthly fee does not make the schedule ambiguous. Two fee-charging tags on one cadence remain `input_unknown`. A fee with a floor and no captured balance is also `input_unknown`.

### What the shadow retries

Only an evaluation the interpreter refuses (`ProductEvaluationException`) is a verdict on the IR and closes an input as `IR_EVALUATION_FAILED` on its first attempt. An outage is not: a failed OpenBao login is `VERIFIER_UNAVAILABLE`, and any other unexpected failure (for example a database error) is stored on the row as `TRANSIENT_FAILURE`; both are retried. An input gets 12 attempts with a back-off that grows by 10 minutes, about 11 hours in all, and then ends under its reason with the suffix `_EXHAUSTED`. A claim whose worker died or could not write the row expires after 15 minutes and counts as an attempt; a row that only ever lost its workers ends as `CLAIM_EXHAUSTED`. The worker renews its claim before each input and writes only while it still holds it, so a late worker cannot change a row another one has taken over or finished.

A transient failure is not a `not_comparable` reason. Watch `openbank_product_shadow_completed_total{outcome}` for outcomes ending `_EXHAUSTED`: that evidence was lost to an outage longer than the retry window. `openbank_product_shadow_persist_failed_total` counts queue rows that could not be written and `openbank_product_shadow_lost_lease_total` claims another worker took over, all with `consumer="billing"`. Comparison metrics are counted only after the row is written. `ProductShadowEvidenceLost` fires when an input ends `_EXHAUSTED` or is closed as `FACTS_EXPIRED` (its facts reached `fact-retention` before it was compared; such a row cannot be reopened), `ProductShadowOutcomeNotWritten` when a row could not be written or a claim was lost and the process still runs 15 minutes later. `ProductShadowStalled` can also mean that every attempt fails as `TRANSIENT_FAILURE`, not only that the scheduler is dead.

A claim covers a whole batch, and when it expires every row still in it is charged an attempt, including rows the worker never reached. About 12 expired claims in a row, roughly 3 hours of a worker that keeps crashing, can therefore close rows as `CLAIM_EXHAUSTED` that were never processed. Attempts already used by retries count towards the same 12. Such an outcome says nothing about the IR or about that row; look for the crash first.

Rows ending in `_EXHAUSTED` can be compared again only while their frozen facts exist, that is until `openbank.billing.product-shadow.fact-retention` (default `P30D`, counted from when the row was queued) erases them. `evaluated_at IS NOT NULL` shows that the facts are still there. Without them a reopened row only ends as `INPUT_UNKNOWN`, and that evidence is lost. There is no endpoint for this. It is a reviewed database change, made after the crash is fixed and while no worker is processing the queue: set `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` and clear `claimed_at`, `completed_at` and `outcome`, only on rows whose outcome ends in `_EXHAUSTED`.

### Shadow pre-switch signal: unsupported facts

In `decision-mode: shadow`, a pinned revision whose billing rules read a fact billing has no read port
for (monthly turnover, pocket balance, segment, event or balance history, a posting) is counted as
`openbank_product_shadow_not_comparable_total{consumer="billing",reason="ir_fact_unsupported"}` and
not compared. This is the same up-front refusal `decision-mode: ir` makes, so a non-zero rate means the
switch would refuse those assessments. The series is registered at 0 at startup: absent means the
shadow service is not running, 0 means no revision has tripped it.

## Day-close participation (ADR-0342, #13167)

Billing reports each completed Prague accounting day to ledger-service as participant `billing`
(`BillingCloseParticipationScheduler`, hourly at :50; `openbank.billing.close.report-cron`, lookback
`openbank.billing.close.lookback-days`, default 3), on its own identity (named oidc-client `m2m`,
Keycloak `openbank-billing`), authorized by the ledger as `ledger.close.participate` for `billing` only.

| Day state | What is reported |
|---|---|
| the cycle is not due (not the cron's day), or the sweep is off | SKIPPED with the reason |
| the cycle was due and has no `billing_close_job_run` row, or a fee of the cycle is still PENDING | nothing yet - the ledger holds the day |
| cycle ran, every fee booked | RAN (journals = POSTED/reversed fees) |
| accounts failed to assess, sweep aborted, or a fee ended FAILED | REFUSED with a fixed category |

A billing cycle records successful assessments and failed accounts separately.
An account-discovery failure records a failed unit. Partial or complete failure
leaves workflow liveness unchanged.

**Missed cycle.** The cron fires once a month in Europe/Prague. `BillingCycleScheduler.catchUp`
(every `openbank.billing.scheduler.catch-up-every`, default 15m, first 2m after boot) runs the sweep
for the due day when the cron has already fired this month and no cycle run is recorded. It is
idempotent by cycle id and never overlaps a running sweep.

**Fee refused into a closed day.** A `409 ACCOUNTING_DAY_CLOSED` marks the fee FAILED at once and
increments `openbank_billing_fee_post_closed_day_refusals_total`. Alert `BillingFeeRefusedIntoClosedDay`
fires. Recover with runbook `0033-billing-fee-refused-into-closed-day.md` (four-eyes re-bill under a new
key recorded in `billing_fee_rebill`).

## Product-catalog reads use this service's own identity

The published-revision read (`ProductCatalogRestClient`, `GET /api/v2/legacy-products/{productId}/published-revision`) is sent with the named OIDC client `m2m`, which authenticates as `openbank-billing` (ROLE_API plus the
`catalog:read` scope), not as the shared `openbank-services` client. product-catalog grants
`catalog.read` to this identity by name (`service-named-catalog-read`); it deliberately refuses the
shared client on ROLE_API alone. If the Keycloak client lacks the `catalog:read` scope, the read is
denied once product-catalog enforces authorization. `M2mOidcClientIdentityWiringTest` pins the
client selection.

## Daily close source evidence

A persisted cycle run owns its date even when the current scheduler is switched off. Pending or
failed fees hold completion throughout their cycle month; switching the sweep off does not cancel
financial work. A non-cycle date is SKIPPED only with no unresolved fee work and a known cycle
owner, or no financial evidence. Posted fees without a completed source cycle remain REFUSED.
Completion reads durable assessed-fee posting states, so ordinary SENT outbox retention cannot
erase its acknowledgement. The bounded recovery window includes the previous calendar month;
source identities are stable across retries. Retain the deployment hold and observe a complete
live month before reviewing enforcement, including the cost of the wider source scan.


Observed due-job obligations are now retained separately from actual run receipts. Disabling or moving a scheduler after a missing-work refusal cannot remove that obligation, including after restart. Only a real completed run or an attributable ledger waiver can resolve it. Observations do not fabricate completed jobs or reconstruct schedules that were never observed. Rollback retains both obligation and run tables.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Billing close participation

The scheduler counts reports confirmed by Ledger, including previously
confirmed reports with unchanged evidence. Reports that Ledger does not
confirm count as failures and leave workflow liveness unchanged.

### Typed ledger fee routing

New fee intents use the dedicated ledger route only when
`OPENBANK_BILLING_RECORD_ONLY_ENABLED` is enabled. Enable it after every dispatcher supports
the typed route. The intent pins the route as it is queued.
Existing intents retain their saved route, including retries after a lost response. A
typed receipt and its record-only command commit together. A typed reversal keeps its
original ledger journal ID and route even after new typed charges are disabled. Keep a
typed-capable dispatcher available until pending commands and reversible typed fees are handled.
The dispatcher restores the synthetic marker from the durable outbox entry for each ledger and
record-only HTTP call. Ordinary queued entries do not inherit a previous entry's marker.
A typed reversal inherits the confirmed charge's synthetic classification, including after
the charge's outbox entry expires.

Before enabling new typed intents, deploy Ledger’s dedicated billing route and confirm that the verified Billing machine can reach it. The Billing workload declares the Transaction Service mTLS listener, a private-CA client certificate, the reloadable trust configuration and the generated ingress edge. After the certificate is ready, activate `QUARKUS_PROFILE=prod,billing-record-only-transport` in the Billing rollout while the feature flag is still off. Check that `transaction.record` admits the intended verified identity from Billing. Validate charge, reversal and replay through the sandbox before changing `OPENBANK_BILLING_RECORD_ONLY_ENABLED`. The code and migration rollout leaves the flag off.

## Independent review of a pending request

**Scope.** `billing.post`, `billing.reverse`.

Match the type of charge, affected posting and amount. A vote cannot post or reverse a fee.

Use `/api/v1/fees/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_OPERATOR`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `billing.approval.read` and
PATCH with `billing.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.billingDisposition` prepares the vote. Its staff session
   needs an operator or admin seat, `agent:view`, `agent:execute`,
   `operator-approvals:decide` and the service role. During human review,
   the checker inspects the evidence, retypes the approval
   UUID and confirms once in the stepped-up console (ADR-0224 D7).
3. PATCH binds an explicit Boolean `approve` to the exact `requestFingerprint`,
   `action` and `createdAt` from GET. The service records one terminal vote
   and repeats the identity checks. After `APPROVED`, only the original maker
   may retry the identical command with `X-Approval-Id` and its usual signing,
   SCA, authorization and idempotency checks where applicable. `REJECTED` ends this proposal.

For 401/403 check authentication, authority and independence. For 404/409
refresh the service queue. After a timeout, reconcile the approval record and
request ID before acting again. Keep evidence and fingerprints out of logs.

**Runtime check.** With `AUTHZ_FOUR_EYES_NATIVE=true` (the runtime default), staff commands
in scope require a positive authorization decision, strong authentication and two distinct
people. A `202` response contains `status: PENDING_APPROVAL` and `approvalId`.
Keep the request unchanged. After an independent vote, submit the same command under the
original staff identity with `X-Approval-Id: <approvalId>`. Preserve the original idempotency
key where applicable. Confirm the final business status before any further attempt.
The service-wide `AUTHZ_FOUR_EYES_ENFORCE` setting governs the other actions.
Verify the store, queue, self-review denial, independent vote and single-use retry after rollout.
