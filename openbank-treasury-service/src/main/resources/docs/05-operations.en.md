# 05 — Operations

## Container image

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

## camt.053 XML intake

Treasury parses untrusted camt.053 uploads through `SecureXml`. Its DOM builder rejects DOCTYPE declarations and external entities before constructing a document. A rejected or malformed upload must be corrected at its source; do not weaken parser settings to accept it. The service does not make an outbound fetch for entities named by the file.

## First checks for a stalled deal

Read the deal and its last transition through the authenticated treasury API before retrying an action. A pending approval still requires a different human approver; a rejected product mandate cannot be cleared with the senior counterparty override. For a booked deal whose financial effect is missing, compare the treasury transition, its outbox delivery and the ledger's idempotent journal result. Replaying the same transition without identifying which boundary failed can obscure a ledger or event-delivery fault.

For reconciliation, inspect the statement's reconciliation result and outstanding breaks. A break represents a difference between expected and observed settlement; do not mark it settled from a successful XML upload alone. The hourly break sweep re-reconciles every statement from the last 31 days, plus up to 50 older statements that still hold an open break, rotating through them so each is visited in turn; a late ledger booking therefore resolves a break whatever its statement's age. Nothing resolves a break except a matching reconciliation: there is no write-off path. The repository runbook `docs/runbooks/svc-treasury.md` covers service health and recovery; deployment configuration remains in GitOps.

## Mutation testing scope

`pitest` targets `com.openbank.treasury.domain.*`, `com.openbank.treasury.application.usecase.*`
and `com.openbank.treasury.nostro.*`. The nostro reconciliation suite (Mt940Parser, NostroMatcher,
NostroBreakBook) is plain JUnit with no Quarkus boot; excluding it from `targetTests` left every
nostro mutant at NO_COVERAGE by construction and masked the real score. Keep new pure-JUnit suites
inside the target set when they cover production classes in the targeted packages.

## Ledger accounting-class rollout (ADR-0341 D3)

Treasury can post by accounting class (the ledger resolves the GL account) or with explicit GL accounts.
`openbank.treasury.ledger.post-by-class` (env `OPENBANK_TREASURY_LEDGER_POST_BY_CLASS`) chooses, and defaults to `false`, which keeps the explicit payload every ledger
understands.

Rollout order, always:

1. Deploy the ledger that carries migration `V32__accounting_class_gl_map.sql`, then confirm it serves
   `GET /api/v1/accounting-classes` (200).
2. Only then set `OPENBANK_TREASURY_LEDGER_POST_BY_CLASS=true` for Treasury and restart it. The flag is read at startup.

Deploying Treasury before the ledger is safe while the flag is `false`.

Nostro reconciliation follows the same switch: with `false` the nostro accounts come from the built-in
shim chart, so an older ledger answering 404 on the class map cannot stop uploads or reconciliation; with
`true` the ledger map is read once per upload or reconcile run. A reversal offsets, per GL account,
exactly what the deal's own journals posted there (`deal_journals.resolved_accounts`), whatever the map
says today: accruals that landed on two accounts across a map re-point are unwound as two lines.

**Reversal refused with 409 `REVERSAL_ACCOUNTS_UNKNOWN`.** A journal being reversed has no recorded
accounts (posted before `V15`, or the ledger's answer could not be paired with its legs) or a record
that does not match its legs. Treasury refuses rather than re-resolving the class against today's
map, and posts nothing; the deal stays `SETTLED`. To proceed:

1. Take the journal id from the error message and read that journal's lines from the ledger (its own
   record of where each leg landed, in sequence order). For a journal posted before ADR-0341 they are
   the fixed `a0000000-0000-0000-0000-00000000<code>` accounts; cross-check, do not assume.
2. Under a change record with a second reviewer, write `deal_journals.resolved_accounts` for that row:
   one `class|role|currency|glAccountId` line per leg, in the order the posting table emits the legs.
3. Retry the reversal (the failed attempt stored no command key, so the same `Idempotency-Key` works).

**Rollback.** With the flag `true` the legs carry no account, so an older ledger (below `V32`) refuses
every line. There is no rollback by configuration alone: set `OPENBANK_TREASURY_LEDGER_POST_BY_CLASS=false` and redeploy Treasury FIRST,
and only then roll the ledger back. Rolling the ledger back first fails every posting until Treasury is
redeployed.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Fixing refusal after a deal state change

Before applying a fixing, the repository re-reads the deal state and schedule version while holding
the deal row lock (`FOR UPDATE`). `CANCELLED`, `REVERSED` and `DRAFT` cause a typed
`DealNotLiveForFixingException` before any cash-flow update or `treasury.cashflow.fixed.v1` outbox
write. This refusal increments `openbank.treasury.fixings{outcome="deal_not_live"}`; `FixingService`
skips the deal without counting an index failure. `MATURED` remains eligible under the existing
state filter, and the REST response shape is unchanged.

`FixingApiIT` covers cancellation committed after the due-flow read and before the locked write:
the response reports zero fixed flows and failures, projected flows remain unchanged, no fixing
event is written, and the refusal counter increases by one.

## Day-close participation (ADR-0342, #13167)

Treasury is a ledger day-close participant under the name `treasury`.
`TreasuryCloseParticipationScheduler` runs at minute 40 of every hour, Europe/Prague
(`openbank.treasury.close.report-cron`). Each run re-offers the last `openbank.treasury.close.lookback-days`
(3) completed accounting days through `PUT /api/v1/ledger/accounting-days/{date}/participants/treasury`.
It reports on treasury's own m2m identity (`service-account-openbank-treasury`), which the ledger
admits under `ledger.close.participate` for this participant only.

- **Evidence.** Each pass of the hourly accrual (`InterestAccrualScheduler`) works as of one Prague
  accounting day. Before it does any work it marks itself in flight in `treasury_close_job_run` (V26).
  When it finishes it records the deals it assessed. It records a refusal when a deal failed to accrue,
  when the ledger answered `409 ACCOUNTING_DAY_CLOSED`, when its budget ran out with deals left, or
  when the pass failed. A closed-day refusal has its own category. If the in-flight marker cannot be
  written, the pass does not run.
- **Outcome and liveness.** Assessed deals are successful units. Failed deals, an exhausted pass
  budget, and failed day-completion, close-evidence, or earlier-day healing work are failed units.
  A mixture is `degraded`; failures without assessed deals are `failed`; neither refreshes liveness.
  A clean pass with no work is `nothing_to_do` and refreshes liveness only after healing finishes.
  Close-evidence failure prevents healing earlier days. Coroutine cancellation and fatal `Error`
  propagate: they are not converted to per-deal or pass-failed evidence and do not record an ordinary
  failed/degraded outcome.
- **Journal dating.** The ledger accepts postings only into an open day. Every treasury journal is
  therefore booked with `entryDate` = today's open Prague day and carries its economic day as
  `valueDate` (an accrual's day, a settlement's value date). This is the decision lending made. A
  catch-up for an earlier day can no longer hit `409 ACCOUNTING_DAY_CLOSED` because that day reached
  CUTOFF. Each journal is recorded in `deal_journals` with its value day (V26 `value_date`).
- **What a day is reported as.** The outbox hold and the DEAD check always run, whatever is due.
  - With the accrual off, the day is REFUSED if it has DEAD events, RAN if it has journals, and
    SKIPPED only if it has neither.
  - With the accrual on, if no pass has completed for the day, nothing is reported and the ledger
    keeps the day in CUTOFF.
  - Otherwise the latest pass decides: RAN, or REFUSED with its counted reasons.
  - The journal count is the number of `deal_journals` rows with that VALUE day: accruals,
    settlements, maturities and reversals.
- **Late journals.** A journal valued on a day that has already ended counts under that day and
  increments `openbank.treasury.close.late_journals`. The next tick re-reports the day with the new
  count, and the ledger stores a report for a closed day as late.
- **Holds.** Any of these holds the day:
  - a pass still in flight;
  - a `treasury.deal.settled|matured|reversed.v1` event associated with that exact deal and lifecycle
    journal value day, still PENDING, DISPATCHING or FAILED in `treasury_outbox` (a DEAD event makes
    the day REFUSED). An event without a matching dated journal holds its creation day;
  - an acknowledged lifecycle journal without its matching committed deal transition. Later lifecycle
    states do not invalidate an earlier committed transition;
  - a settlement or maturity valued on the day that was recorded after the latest completed accrual
    pass started. A pass filed under a later day counts, because after midnight it accrues the day too.
- **Stale threshold.** It is derived and never configured on its own. The pass checks
  `openbank.treasury.accrual.pass-budget` (20 minutes) before every deal and before every accrual day.
  It therefore cannot run past the budget by more than one posting, so `TreasuryCloseJobs.staleAfter` is
  the budget plus 30 minutes. An older marker means the pass died, and the day is reported REFUSED
  (`pass started and never completed`).
- **Healing.** A complete pass (no failed deal, none left over) has accrued every earlier day. It
  re-records each lookback day that is REFUSED or unrecorded as RAN, unless that day's own pass is
  still live.
- **Recorded before committed.** Settle, mature and reverse record the journal in its own transaction
  as soon as the ledger accepts it, before the deal's state change commits. If that commit rolls back,
  the journal is still counted, but the day is held until its lifecycle transition commits. A retry posts under the same idempotency key, gets the original journal
  back, and finds it recorded.
- **Posting intents (#13883).** Before contacting the ledger, settle, mature and reverse of LEGACY products write a
  `deal_posting_intent` row (V31) keyed by the journal's idempotency key. The deal save completes it in
  the transaction of the state change. An OPEN intent means the ledger may hold a journal treasury has
  not applied, so it holds its value day. `PostingIntentReconcileScheduler` (every 5 minutes) claims
  intents older than `openbank.treasury.posting-intent.grace` (`FOR UPDATE SKIP LOCKED` plus a lease,
  so two pods never resume one) and re-runs the command under the same key; the ledger answers with
  the original journal. It resumes an intent as its stored actor only while it is younger than
  `max-resume-age` (4h, by age, not the calendar: the intent already pins its value day). An older
  one is escalated: it stays OPEN and holding its day, and is never claimed again, so escalated
  intents cannot starve resumable ones. While a deal has an open intent, or a reversal or maturity
  intent an operator closed (its journal may be in the ledger although the deal reads SETTLED), the
  accrual skips THAT deal only, re-checking before every day: every other deal accrues and the pass
  completes, while the day report counts the deferred deal as unaccrued (REFUSED, `deferred by an open
  or operator-closed posting intent`) until the command is re-issued. A reversal that finds a journal
  recorded after it read the deal's journals does not post (409; re-issue it). Each accrual day records
  an ACCRUE intent before its ledger call (completed when its journal is recorded), and the database
  admits one open lifecycle intent per deal (settlement, reversal, maturity or accrual day; an
  operator-closed settlement, reversal or maturity keeps the slot until re-issued): whichever comes
  second answers 409 or, for an accrual, defers. A reversal of an unsettled deal claims the slot while
  it decides. Accrual-day intents are resumed however old they are. `mature` and
  `reverse` also refuse (409) while the deal has another open or operator-closed posting intent, so a
  failed reversal cannot be followed by a maturity.
  The ledger's coded `409 ACCOUNTING_DAY_CLOSED` closes an intent REFUSED (no journal exists) when the
  intent is fresh or older than the grace; every other failure leaves it OPEN. The pod refuses to
  boot unless the grace is at least four times one ledger call (connect + read timeout, no retry).
- **Matrix products have no posting intent.** FX_SWAP, FRA, IRS, REPO and REVERSE_REPO post through the posting-rule matrix under deterministic per-event or per-flow journal keys, so a replay returns the original journal. A crash after the ledger accepted a journal and before treasury recorded it is NOT covered by an intent or the day-close hold; follow-up pending.
- **A stuck intent.** `TreasuryPostingIntentStuck` fires when the oldest open intent is over 20
  minutes old (gauges `openbank.treasury.posting_intents.open` and `.oldest_age_seconds`, -1 when
  unreadable; promtool-tested). Read `last_error` on the row. Either re-issue the deal command through
  the API, which re-posts under the same key and completes the intent, or close it:
  `POST /api/v1/treasury/deals/{id}/posting-intent/close` with
  `{"event": "SETTLED|MATURED|REVERSED", "reason": "..."}`. That needs the OPA action
  `treasury.posting-intent.close` (approvers, never an agent), a person, and four eyes: not the
  posting's own actor nor the deal's approver. An intent younger than the grace or under a live
  reconciler claim answers 409 `POSTING_IN_FLIGHT` (retry later); 404 means none is open. The close
  sets CLOSED_BY_OPERATOR (who and why stay on the row) and releases the hold. A journal may still
  exist, so a later re-issue reopens the intent with its FIRST value day; it becomes the re-issuer's
  decision (their actor and time), so the grace and four eyes apply to it afresh. Every transition is
  appended to `deal_posting_intent_history`, whose triggers refuse UPDATE, DELETE and TRUNCATE from
  the service (not from the table owner, who can disable a trigger). A journal that lands after a
  close is recorded there as `JOURNAL_APPLIED_AFTER_CLOSE` with the prior status, counted in
  `openbank.treasury.posting_intents.applied_after_close`, alerted on
  (`TreasuryPostingIntentJournalAfterClose`: re-report that value day) and never written over the close.
- **Operating it.** Under `shadow` mode the ledger only counts a hold. Under `enforce` an operator
  reviews a REFUSED day and waives it on the ledger's day-end page.

## Nostro reconciliation by value date (#13886)

A correspondent's statement is dated by the day it booked each movement. Its OPBD and CLBD
balances are booked balances: OPBD plus the entries booked in the period equals CLBD. Treasury
records that day as the ledger line's **value date**. It enters a late settlement in the ledger's
open day (its entry date) but values it on its economic day. Lines are therefore matched by value
date, and both balances are compared by value date too.

- **Read window.** For a statement period `(openingDate, statementDate]` the reconciliation reads
  ledger lines entered in three ranges:
  - the 7 entry days up to and including `openingDate`;
  - the period itself;
  - the 7 entry days after `statementDate`.

  Lines valued inside the period are the period's lines, whatever day they were entered.
- **Balance shift.** The ledger answers balances by entry date. Each balance (as at `openingDate`
  and as at `statementDate`) is shifted to its value-dated equivalent from the lines already read.
  The shift adds lines entered after the balance date but valued on or before it. It takes out
  lines entered on or before the balance date but valued after it. Only lines in the statement
  currency count. Nothing is posted, and no extra ledger call is made.
- **Not shifted.** These lines still show as a balance difference, never as a false clean:
  - a line entered more than 7 days after its value date;
  - a line entered more than 7 days before `openingDate` and valued after it;
  - a movement the correspondent booked on a day other than the value date the bank recorded.
    That line is also unmatched.

## Closing a nostro break that will never match (ADR-0369, #14770)

A STATEMENT-side break is in scope only for its own statement, and a statement never changes, so
reconciliation cannot close it. After investigation it is closed by a four-eyes manual resolution:

1. `POST /api/v1/treasury/nostro/{account}/breaks/{breakId}/resolution` with `{"reason": "..."}`
   (10-500 characters) and an `Idempotency-Key`, by `ROLE_TREASURY_APPROVER`. The break stays open
   and still counts in `openbank_treasury_nostro_breaks_aged` until approval.
2. `POST .../resolution/approve` with `{"proposedAt": "..."}` (the proposal you read) and an
   `Idempotency-Key`, by a DIFFERENT person holding `ROLE_TREASURY_SENIOR_APPROVER`. The proposer,
   or one person holding both roles, gets 422 `FOUR_EYES_VIOLATION`. A proposal that changed since
   you read it is 409. `POST .../resolution/reject` with a reason clears a proposal instead.

Agents and service accounts are refused at every step. Every step is appended to
`nostro_break_resolution_history`. Nothing is posted. A manually closed break stays closed when the
sweep observes it again (the sweep re-reads old statements hourly); a break closed by a match still
reopens. Read the result with `GET .../breaks?includeResolved=true` (`resolutionKind`, `resolvedBy`,
`resolutionReason`, `proposedBy`).

## Daily close source evidence

Completion compares persisted accrual receipts, durable deal journals and committed lifecycle
transitions. Pending/dead journal events, open posting intents, unapplied acknowledgements and
unfinished accrual passes emit REFUSED, including after a prior RAN or a scheduler disable.
Only a day with no due/historical job or unresolved financial work may be SKIPPED; actual completed
journals remain visible when accrual is off. Refresh includes the previous calendar month and
unchanged source receipts keep their identity. Later work invalidates the frozen close proof.
Keep deployment holds until the full live month and the bounded scan's production cost are reviewed.


Observed due-job obligations are now retained separately from actual run receipts. Disabling or moving a scheduler after a missing-work refusal cannot remove that obligation, including after restart. Only a real completed run or an attributable ledger waiver can resolve it. Observations do not fabricate completed jobs or reconstruct schedules that were never observed. Rollback retains both obligation and run tables.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## TreasuryFundingExceeded

The reported contra (nostro / settlement) balance stayed below zero for 15 minutes (#12115).
If the monitor cannot read the ledger's account map, it retains the last reported balance.

1. Confirm the funding monitor is current and check the balance against the ledger. Read the
   account's journals for the day (`GET /api/v1/journals`) to identify any unfunded outflow.
2. If the ledger confirms the shortfall, book the covering borrowing through the normal deal
   lifecycle or reverse the offending deal before the next settlement.
3. A monitor that stopped running is a separate alert (workflow liveness, ADR-0237), not this one.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## MCP staff decision (#20857)

Use the native treasury approver grant and the pending deal ID. Review the current deal revision, the maker and submitter and any override before deciding. Approval can immediately book the deal. Rejection returns the deal to draft. A changed revision requires a fresh inspection. Reconcile a timeout against the trade history and journals before retry.
