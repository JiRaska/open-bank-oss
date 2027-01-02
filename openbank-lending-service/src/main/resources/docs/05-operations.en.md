# Operations

## Build

```
./gradlew :openbank-lending-service:build
./gradlew detekt ktlintCheck koverVerify build   # local gate before a PR
```

The container image is assembled by `.github/workflows/Dockerfile.deploy`, which starts `FROM openbank-golden-runtime:local`: Temurin 25 jlink with CDS on `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, no shell, no apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe sits at `/opt/openbank/health`. This document describes the recipe in this worktree; it does not establish cluster deployment of that base (ADR-0410).

- Convention plugin `openbank.quarkus-service` (ADR-0049 D1).
- Coverage floor: kover **40% LINE** (money-path baseline, ratchet-only; aspirational target 70%). REST/CDI/reflection classes are excluded from the metric.
- Image: **fast-jar only** (`-Dquarkus.package.jar.type=fast-jar`); Dockerfile.deploy COPYs `quarkus-app/` onto the golden runtime. Build host-side (`openbank-infra/scripts/build-push-service.sh openbank-lending-service`), never in-Docker Gradle.

## Configuration (key env vars)

| Var | Default | Purpose |
|---|---|---|
| `POSTGRES_PASSWORD` | `CHANGE_ME_LOCAL_DEV_ONLY` | DB credential. ⬜ No `BootstrapVerifier` exists, so nothing blocks this placeholder at startup (#8426) — in prod the value arrives through `secretKeyRef` from ESO/OpenBao in `lending-service.yaml` (ADR-0007) |
| `OIDC_CLIENT_SECRET` | `CHANGE_ME_LOCAL_DEV_ONLY` | Keycloak client secret |
| `QUARKUS_OIDC_AUTH_SERVER_URL` | `http://localhost:8080/realms/openbank` | OIDC issuer |
| `LEDGER_SERVICE_URL` | `http://localhost:8101` | ledger-service REST client base |
| `LENDING_LEDGER_BACKEND` | `none` | `rest` activates `RestLedgerPostingAdapter` (build-time gated) |
| `LENDING_LEDGER_SYSTEM_ACTOR_ID` | `…00aa` | `createdBy` on ledger journals |
| `LENDING_GL_*` | (UUID defaults) | GL leaf accounts: loans-receivable, funding-clearing, interest-income, interest-receivable, loan-loss-expense, loan-loss-allowance |
| `LENDING_ACCRUAL_EVERY` | `24h` | Interest-accrual pass interval |
| `LENDING_ACCRUAL_BATCH_SIZE` | `500` | Installments per accrual pass |
| `LENDING_PROVISIONING_EVERY` | `24h` | Daily IFRS 9 provisioning interval (ADR-0028 Phase 3) |
| `LENDING_PROVISIONING_BATCH_SIZE` | `500` | Eligible loans per query; the cycle continues until the date's unprovisioned population is exhausted |

`LENDING_LEDGER_BACKEND` is **build-time** (`@IfBuildProperty`): it selects the adapter at image build, not at runtime.

Compliance-pack refresh uses `lending.compliance.refresh-initial-delay` (default `10s`) before its first scheduled pass.

## Ports & probes

- **App:** `8126`. **Management:** `8086`, root-path `/q` (`quarkus.management.enabled=true`).
- **Health (SmallRye):** `/q/health`, `/q/health/live`, `/q/health/ready` on the management port.
- **Metrics:** Micrometer → Prometheus at `/q/metrics`. **Tracing:** OpenTelemetry OTLP → `http://localhost:4317` (`service.name=openbank-lending-service`).
- **Docs:** `/q/openbank/docs` (Docs-as-Service, ADR-0019). **Swagger UI:** `/api/docs`.
- Security headers set globally (HSTS, CSP `default-src 'self'`, X-Frame-Options DENY, nosniff, Referrer-Policy, Permissions-Policy). Logs are JSON in non-dev.

## Serverless tier (ADR-0057)

Lending is a **money-path service**, and money-path services are **T0** by default (`rules.yaml: t0_baseline = money_path_services`) — always-on, no scale-to-zero. T0 membership is sacred: demotion would require an ADR-0030 threat model + 2 approvals. Note the in-process scheduled servicing loop (interest accrual) also argues against scale-to-zero.

## SLO (target)

_These are design-target SLOs for a production-shaped deployment — they are not measured, guaranteed, or met in the single-node sandbox._


| Metric | Target |
|---|---|
| Availability | 99.9% (T0, always-on) |
| Read latency (p99) | < 200 ms |
| Decision/disburse latency (p99) | < 500 ms (includes ledger posting hop when `backend=rest`) |
| Outbox dispatch lag | < 10 s (dispatcher ticks every 5 s) |
| RTO / RPO | 15 min / 5 min (see DORA mapping, [06 — Compliance](./06-compliance.md)) |

## Runbooks

### Outbox backlog growing
`lending_outbox.status` rows stuck unsent and `attempt_count` climbing ⇒ check Kafka connectivity and `last_error`. The dispatcher (`@Scheduled every 5s`, batch 25, `SKIP` overlap) retries automatically; a persistent backlog points at the broker or topic `openbank.lending.events`. Do not delete rows — they are the at-least-once delivery guarantee.

### Evidence bundle and SENT-row retention (#11900)
`GET /api/v1/lending/applications/{id}/evidence` reads audit-service's chain (`GET /api/v1/audit/evidence/{id}`, `AUDIT_SERVICE_URL`) with the **caller's own token** — never the m2m client. 401/403 from audit-service pass through; anything else is **503**. There is deliberately no fallback to `lending_outbox`.

`lending_outbox` purges delivered rows like every other outbox (ADR-0329), but the switch is **off** here (`LENDING_OUTBOX_RETENTION_ENABLED`, default `false`) until this parity check passes once. audit-service subscribed to `openbank.lending.events` on 2026-07-31; events older than the topic's retention at that moment may never have reached the chain, and purging them from the outbox would lose them.

1. Exact match by event id (audit uses the producer's `eventId` as `entry_id` when the payload carries one). Export the lending ids, then look them up in audit:
   ```sql
   -- lending DB
   SELECT event_id FROM lending_outbox WHERE status = 'SENT';
   -- audit DB, with those ids loaded into a temp table `lending_ids(event_id uuid)`
   SELECT l.event_id FROM lending_ids l LEFT JOIN audit_entries a ON a.entry_id = l.event_id WHERE a.entry_id IS NULL;
   ```
2. Backstop for payloads without an `eventId` (audit then keys the entry by Kafka address): per-application counts must not be lower in audit.
   ```sql
   -- lending DB
   SELECT aggregate_id, count(*) FROM lending_outbox WHERE status = 'SENT' GROUP BY 1;
   -- audit DB
   SELECT aggregate_id, count(*) FROM audit_entries WHERE source_service LIKE '%lending%' GROUP BY 1;
   ```
3. Zero missing ids and no application with fewer audit rows ⇒ set `LENDING_OUTBOX_RETENTION_ENABLED=true`. Anything missing ⇒ do **not** enable; those loans' evidence exists only in the outbox and needs a replay into the chain first.

### Ledger posting failing
When `LENDING_LEDGER_BACKEND=rest`, postings go through `LedgerCallGuard` (fault tolerance) to `ledger-service POST /api/v1/journals`. Failures surface in disburse/repay/writeoff. Verify `LEDGER_SERVICE_URL`, the service OIDC token, and that GL `LENDING_GL_*` accounts exist in the chart. Postings are idempotent (reference = ledger idempotency key), so safe to retry.

### Interest accrual pass not running / lagging
Check the `InterestAccrualScheduler` logs ("interest accrual pass: N installments accrued"). Interval is `LENDING_ACCRUAL_EVERY` (default 24h, delayed 30s). The pass is idempotent (`interest_accrued` flag); a missed window self-heals on the next tick because it selects all due-but-unaccrued installments.

### IFRS 9 provisioning cycle not running / no delta posted
Check the `ProvisioningCycleScheduler` logs ("IFRS 9 provisioning cycle {period}: N loans assessed, M provisioning journals posted"). The default interval is 24h (delayed 60s), and `period` is the reporting date (`yyyy-MM-dd`). The pass scans nonterminal exposures missing that date's row in successive batches until a short batch proves exhaustion. Zero journals can be correct when ECL is unchanged; verify the `loan_provisioning` rows and `openbank_lending_provisioning_unprovisioned` gauge instead of inferring completeness from posting count. A failed pass or nonzero missing count is **not** a completed reporting date. A restart on the same date can resume idempotently. After the date changes, current loan, installment, collateral and risk state cannot be silently backdated to reconstruct an unfinished prior date; that requires controlled reconciliation or persisted historical inputs.

Each pass commits a `provisioning_cycle_run` row as `RUNNING` **before** its first loan posting, then records `COMPLETE` only after a zero-missing coverage read. A crash leaves `RUNNING`; a shortfall or unreadable coverage leaves `INCOMPLETE`. At the next run, calendar days skipped since the last recorded date are inserted as `MISSED`; the first recorded date is the deployment baseline. Inspect `SELECT period, status, started_at, checked_at, missing_loans FROM provisioning_cycle_run WHERE status <> 'COMPLETE' ORDER BY period` and the `openbank_lending_provisioning_unresolved_prior_days` gauge. A successful newer date neither clears these rows nor records workflow success while an older row is unresolved; the `LendingProvisioningPriorDayUnresolved` alert pages on that condition.

For an earlier-date gap, preserve the run row and compare its committed `loan_provisioning` rows and allowance outbox references with the period's independently retained loan and ledger evidence. Reconstruct neither missing rows nor journals from today's mutable loan, installment, collateral or risk state. Record the affected population, uncertainty, reviewer decision and the references of any approved **current-date** accounting adjustment in the reconciliation case. The run row remains unresolved until a reviewed reconciliation closure mechanism is implemented; do not relabel it `COMPLETE` merely to silence the alert.

For same-date retries, inspect `SELECT period, attempt_id, event_type, occurred_at, missing_loans FROM provisioning_cycle_attempt WHERE period = :day ORDER BY id`. Each STARTED and measured COMPLETE/INCOMPLETE event is append-only. A STARTED event without a result means the process stopped or the pass failed before coverage could be recorded; a later attempt does not erase that evidence. A stale attempt cannot record a result over a newer attempt's reporting-day status. V26 backfills only the last start and result already present in the summary before this history table existed; do not infer older attempts from it.

### Ledger backfill (one-off, #10746)
For loans whose GL history never reached the ledger (#6057). ROLE_FINANCE or ROLE_ADMIN (humans only), two different people (#10618). The admin console runs the whole flow under Balance sheet & risk → Ledger backfill.
1. **Dry-run** (writes nothing): `GET /api/v1/lending/ledger-backfill/plan?cutoverDate=<today>&disbursedBefore=<date>`. Check `executable=true`, `journalCount`, `plan.tieOut[*].ties=true` (Loans Receivable after == lending unpaid principal per currency) and `glTotals`. Confirm in ledger that none of the `loan:<id>:…` references exist yet.
2. **Propose** (maker): `POST /api/v1/lending/ledger-backfill/requests` `{"cutoverDate":"<today>","disbursedBefore":"<date>"}`.
3. **Approve** (checker, a different finance user or admin): `POST /requests/{id}/decide` `{"approve":true,"reason":"…"}`. Self-approval answers 422.
4. **Execute**: `POST /requests/{id}/execute?execute=true` on the cut-over day. Without `execute=true` it only returns the plan. 409 means the book moved since approval, the cut-over date passed, or another run holds the lease: propose again.
5. A loan whose leg fails stops at that leg, the others continue, and the request stays APPROVED. Fix the cause and run step 4 again. Legs already booked replay as no-ops in ledger.
6. **Reverse**: reverse each journal in ledger-service (`reverseJournal`), finding them by idempotency key `loan:<id>:…`. The reversal lands in the current open day.
Journals are booked on the cut-over date, with the original event date as `valueDate`. GL only: nothing is ever credited to a customer account.

### Late provisioning migration V26 (#13026)

V26 reached main after V27. With `validate-on-migrate: false`, default Flyway ordering can leave V26 unapplied even when startup migration returns successfully. The lending GitOps Rollout temporarily sets `QUARKUS_FLYWAY_OUT_OF_ORDER=true` so a database already at V27 can create `provisioning_cycle_attempt` and `provisioning_cycle_run.current_attempt_id`.

Keep deployment holds and image promotion controls in place. Before an authorized rollout, inspect each target database's `flyway_schema_history`; source history and CI do not establish deployed migration state. After migration, verify successful V26/V27 entries, the attempt schema, and preservation of existing provisioning summaries and signature hashes. Repeated migration must not duplicate the V26 backfill.

Remove the temporary GitOps environment entry only after **every** target database records successful V26. Retain the exact historical order exception while Git still shows V27 arriving first. Preserve committed SQL identities; this recovery does not use Flyway repair or renumbering. Schema rollback is described in V26 and requires exporting attempt history before removing it.

### Flyway checksum mismatch on startup
Never rewrite an applied migration. Set `QUARKUS_FLYWAY_REPAIR_AT_START=true` transiently, let the DB settle, then remove it.

## Metric naming

Custom Micrometer counters carry the `openbank.` prefix (enforced by the `metric-name-prefix` CI gate). The origination SLA counters are scraped as `openbank_lending_origination_docs_sla_reminder_total` and `openbank_lending_origination_four_eyes_sla_escalation_total`; the earlier unprefixed `lending_origination_*` names are no longer emitted after this version is deployed, so any external query on them must be updated.

## Deploy

GitOps (ArgoCD) per the platform pattern. For image-tag merge conflicts take `--ours` (freshly-built tag), `--theirs` for RBAC/config/env (CLAUDE.md). Version bumps and changelog are owned by release-please from Conventional Commits — never hand-edit `version.txt` or `CHANGELOG.md`.

## Shared configuration defaults

This service's `application.yaml` does not declare the HTTP security response headers (`quarkus.http.header.*`). These values come from the fleet defaults in `openbank-libs-runtime/src/main/resources/application.yaml`, which is on every service classpath at a lower precedence than the service's own file. The values are identical to what this service used to declare itself. To change one for this service only, set it in this service's `application.yaml`; the service file takes precedence.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.

## Day-close participation (ADR-0342, #13167)

Lending reports each completed Prague accounting day to ledger-service as participant `lending`
(`LendingCloseParticipationScheduler`, hourly at :40; `lending.close.report-cron`, lookback
`lending.close.lookback-days`, default 3). The evidence is `lending_close_job_run` (V28): one row per
day and job (`accrual`, `provisioning`).

| Day state | What is reported |
|---|---|
| both passes ran, nothing refused, allowance journals delivered | RAN (journals = accrual journals + SENT allowance rows) |
| a pass has not run, is in flight, or allowance rows are still in the outbox | nothing yet - the ledger holds the day |
| accrual answered `409 ACCOUNTING_DAY_CLOSED`, failed, or stayed truncated after its drain budget | REFUSED with a fixed category |
| provisioning left exposures unprovisioned, could not count coverage, or failed; an allowance row went DEAD | REFUSED with a fixed category |
| an in-flight marker older than drain-budget × (lookback + 1) + 30m (70m by default) | REFUSED `pass started and never completed`; the next accrual pass re-runs that day and re-records it |
| both intervals `off` | SKIPPED |

The accrual drains truncated batches within `lending.servicing.accrual.drain-budget` (PT10M) and
`max-drain-rounds` (100), and each pass first re-drains earlier lookback days still REFUSED as
truncated, re-recording them RAN once nothing is left. A REFUSED day stays held until a later RAN
report or an operator waiver on the ledger. A report that reaches the ledger after the day closed is
stored `late` and never moves the day. Metric: `openbank_close_participation_reports_total{participant="lending"}`.
Ordinary reporting failures are recovered without refreshing `lending-close-participation` liveness;
coroutine cancellation and fatal `Error` propagate from `reportRecentDays()` instead and likewise record no success.

### Durable accrual receipts (#13708)

Before contacting ledger, `lending_accrual_progress` (V28) commits the installment's complete dated
journal request, deterministic reference and transaction identity. A retry reuses that request,
including its original date and GL accounts. It does not rebuild it from the current clock or chart.
Only a POSTED response with matching transaction identity and entry date confirms the intent.
A closed-day refusal remains visible; the same idempotency key is never retargeted to another date.

One local database transaction completes the intent, marks the installment, writes its existing
`loan.interest_accrued` outbox event, and increments work-day items and actual receipt-day journals.
A later installment failure cannot discard a committed prefix. An acknowledgement followed by a
local rollback leaves the intent pending; retrying its exact request can reconcile it once.
Pending intents prevent RAN. Erasing an unresolved intent follows the installment lifecycle and
sets scoped aggregate `unreconciled` evidence for its work/requested dates; later successful passes
cannot clear it. Use the existing controlled ledger reconciliation/waiver process for disposition.
No per-customer tombstone or new retention period is introduced. Rollback retains V28 tables and
pending evidence; reverting code does not prove an unresolved remote posting absent.

## Daily close source evidence

Completed accrual/provisioning receipts and their in-flight markers remain relevant after a
scheduler is disabled. Missing, running or unresolved allowance work emits a stable REFUSED,
revoking an earlier positive result. V30 retains actual allowance delivery acknowledgements
atomically with SENT, separately from the disposable outbox. Its date index supports the bounded
monthly audit scan. An existing database's coverage starts on the next Prague calendar day;
earlier purged delivery history is unknown and cannot qualify. Fresh databases begin with full
coverage of their subsequently written facts. A reviewed cutover is required for legacy history.
Rollback retains receipts, coverage and financial history. Keep the deployment hold and require
a full live month plus production-volume scan timing before activation.


Observed due-job obligations are now retained separately from actual run receipts. Disabling or moving a scheduler after a missing-work refusal cannot remove that obligation, including after restart. Only a real completed run or an attributable ledger waiver can resolve it. Observations do not fabricate completed jobs or reconstruct schedules that were never observed. Rollback retains both obligation and run tables.

## Dated loan lifecycle facts (#9890)

Lending publishes version 1 of `loan.exposure_fact` on the existing lending events topic. The
lending outbox records paid installments, schedule replacement and final closure, write-off or
unwind in the local transaction that writes the corresponding source change. Disbursement facts
carry the original booking time and a separate cash confirmation time. Lending emits them in the
same outbox transaction as the legacy disbursement event, once the loan journal is posted and the
borrower credit returns `COMPLETED`. The same completion check applies to an idempotent replay.
A paid installment reports scheduled principal and interest applied and the remaining scheduled
principal. Early settlement notices and acceleration can precede final closure.

AnaCredit stores these facts separately. Pre-existing loans need independently verified historical
evidence for reconciliation. See #9890 for the reporting inputs still outstanding.

## Client certificate reload (outbound mTLS)

Every named `quarkus.tls.<name>` configuration that presents a client certificate to a peer's
8443 listener sets `reload-period: 1h`. cert-manager renews the mounted client certificate
before it expires; without a reload period the process would keep presenting the old one until
the peer rejects it, while every expiry signal measured the renewed Secret and read healthy.
After a renewal the new certificate is in use within an hour, with no restart. The
`tls-certificate-reload` gate keeps every such configuration covered.

## Schema management

Hibernate never manages the schema: `quarkus.hibernate-orm.schema-management.strategy` is `none` and Flyway owns every DDL change. The key replaces `database.generation`, which Quarkus 4 removes (#17914).

## Telemetry export settings

The OTLP exporter protocol (`grpc`) and the trace sampler are pinned in `application.yaml` to the values this service ran with before the pin, so the Quarkus 4 default changes (http/protobuf, 10% sampler) cannot alter them silently (#17914). The sampler ratio itself is tracked in #17923.

## Unfinished loan repayments

A repayment is committed as `PENDING` before the borrower is debited. Interest that is due and not yet
accrued is accrued first; if its accounting day has closed meanwhile, the accrual moves to the open day. If the debit, a ledger posting or
the final write has no known outcome, it stays `PENDING`, and the loan refuses other repayments,
write-off, reschedule, settlement and withdrawal until it is finished. Every retry reuses the committed
split and references, so nothing is charged or posted twice.

The `lending-repayment-recovery` job runs every `lending.repayment.recovery-interval` (env
`LENDING_REPAYMENT_RECOVERY_INTERVAL`, default `60s`) and retries up to 20 repayments per pass. Each is
tried five minutes after it was requested and then every five minutes. The caller can also repeat the
original request with the same `Idempotency-Key`, or the same installment repay call, at any time.

| Metric (tag `service="lending"`) | Meaning |
|---|---|
| `openbank_lending_repayment_pending` | Repayments that are `PENDING` |
| `openbank_lending_repayment_pending_oldest_age_seconds` | Age of the oldest one, 0 when there is none |

A repayment becomes `REFUSED` only when the account was certainly not debited: transaction-service holds
a `FAILED` transaction under its reference, or it rejected the only request ever sent with 400 or 404. A
rejection that follows an unanswered request proves nothing about the earlier one, so the repayment stays
`PENDING`. Once `debit_confirmed_at` is set, the repayment can no longer be refused. It completes when the
ledger has accepted every line; until then it stays `PENDING`.

Missing cover is normally seen as one unanswered request followed by a refusal, because the payment takes
longer to give up than lending waits. These cases do not end by themselves:

| Case | `debit_confirmed_at` | What to check |
|---|---|---|
| The first debit request had no answer, and every later one is rejected with 400 or 404 | empty | Whether transaction-service holds a transaction under `debit_reference` |
| The transaction stays `PENDING` or `PROCESSING`, or it was `REVERSED` | empty | The payment workflow, or who reversed the transaction and why |
| transaction-service keeps answering 403, 409 or 422 | empty | Authorization, the account's state, and what it holds under the reference |
| The ledger refuses the interest accrual for a reason other than a closed day | empty | The refusal in the lending log. No money was taken |
| The ledger refuses a line, for example for an inactive GL account | set | The refusal in the lending log. The borrower was debited |
| The loan left the book although the repayment was open | either | How it got there; no known path does this |

`LendingRepaymentPendingTooLong` fires when the oldest one is older than 30 minutes for five minutes. Find
the rows with
`SELECT id, loan_id, source, requested_at, debit_attempts, debit_confirmed_at FROM loan_repayment WHERE status = 'PENDING'`
and check what transaction-service and the ledger hold under their references. There is no endpoint that
closes such a repayment by hand. Do not edit the row.

An accrual stores its complete ledger request in `lending_accrual_progress` before it is sent, and a retry
sends exactly that request. If a deploy changes the format of the stored request while an accrual is
unfinished, the new version refuses it with `Persisted accrual request schema changed; reconciliation is
required`. The installment then stays unaccrued, and a repayment that needs the accrual stays `PENDING`.

- Before such a deploy, check that
  `SELECT installment_id, loan_id, reference, requested_date FROM lending_accrual_progress WHERE completed_at IS NULL`
  returns nothing. Otherwise let the running version finish those accruals first.
- If it has already happened, go back to the version that wrote the request, within the rollback limits of
  its migrations, let it finish the accruals and deploy again. If you cannot go back, the new version needs
  a fix that also reads the old format.
- Do not edit or delete the row: the ledger may already hold a journal under `reference`.

A ledger backfill void marks each loan in `loan_ledger_void` before it offsets the first leg. Just before
the mark, and again before the loan becomes `UNWOUND`, the void compares the loan's ledger legs with the
approved plan under the loan lock. A loan that differs, has a repayment or has an accrual without a
receipt fails and is not marked. A marked loan takes no repayment, accrual, provisioning, write-off,
reschedule or termination step. The mark is never removed: a leg without an answer may be in the ledger.
If a void stops half way, run the same request again, or propose a new void when its date has passed or
the plan changed. When another loan can no longer be voided, the new plan covers only the marked loans.
Until then they also show as unprovisioned.

## Unfinished settlements and withdrawals

A settlement or withdrawal commits its amounts and references to `loan_exit` before the first ledger
posting. If a posting or the final write fails, the row stays open (`completed_at IS NULL`), and the loan
refuses repayments, write-off, reschedule, a backfill void and every other termination step. No interest
accrual starts on it; provisioning goes on, because the loan is still on the book. The loan keeps its
previous status until the exit is finished. Every retry books the committed amounts under the committed
references; an expired quote or a closed cooling-off window does not stop it.

The `lending-repayment-recovery` job retries open exits in the same pass and at the same pace as repayments,
also up to 20 per pass. The caller can repeat the original request at any time.

| Metric (tag `service="lending"`) | Meaning |
|---|---|
| `openbank_lending_exit_open` | Settlements and withdrawals that are not finished |
| `openbank_lending_exit_open_oldest_age_seconds` | Age of the oldest one, 0 when there is none |
| `openbank_lending_exit_earlier_journal_total` | The ledger already held a journal under a reference of an exit. `amount` is `same`, `different` or `unknown` |

`LendingExitOpenTooLong` fires when the oldest one is older than 30 minutes for five minutes. Find the rows
with
`SELECT loan_id, kind, requested_at, principal_reference, charge_reference FROM loan_exit WHERE completed_at IS NULL`,
read the refusal in the lending log, and check what the ledger holds under both references. The usual cause
of a permanent refusal is the ledger's own configuration, for example an inactive GL account. Fix it there;
the next retry finishes the exit. There is no endpoint that cancels an open exit, because part of it may
already be booked. Do not edit the row.

A withdrawal or a settlement first finishes the interest accruals that had begun on the loan. While the ledger
refuses one, the caller gets `WITHDRAWAL_INCOMPLETE` or `SETTLEMENT_INCOMPLETE`, the request stays recorded, and
the ledger holds nothing under `withdraw-<loan>` or the settlement references yet. The lending log then names the
exit with the refusal of the accrual. Look for it with
`SELECT installment_id, reference, requested_date FROM lending_accrual_progress WHERE loan_id = '<loan>' AND completed_at IS NULL`
and fix what the ledger refuses; a closed accounting day needs nothing, the accrual moves to the open day by
itself. For `Persisted accrual request schema changed` see the accrual rules above. The next retry finishes the
accrual and then the withdrawal or settlement.

The version before `loan_exit` kept no record of a failed attempt. Before you retry a settlement or
withdrawal that failed on that version, compare what the ledger holds under `settle-<quote>-principal`,
`settle-<quote>-compensation`, `withdraw-<loan>` and `withdraw-interest-<loan>` with what is owed now.

If one is retried without that check, the ledger answers with the old journal, and the exit is still completed.
`openbank_lending_exit_earlier_journal_total{amount="different"}` then rises, `LendingExitAmountDiffers` fires and
the lending log names the reference and the loan: correct the difference in the ledger. The alert ends after
six hours by itself. `same` and `unknown` are counted only on the first attempt. They are usually harmless,
because a lost answer or a second pod causes `same` too, so there is no alert on them.

## Product-IR shadow comparator (ADR-0352 phase 3)

Lending decides every repayment split itself. Each decision is also written to
`lending_product_shadow_input`, in the transaction that commits the repayment. `ProductShadowScheduler`
decides it again later with the signature-verified product IR of the catalog revision the loan is pinned to
and counts agreement or divergence. It posts nothing, and there is no mode in which the IR decides.

A repayment never waits for the catalog, OpenBao or the comparator. The only new way for it to fail is the
insert itself, before any money moves. An input that cannot be built is dropped and counted as
`input_unknown`. A repayment refused with `REPAYMENT_EXCEEDS_DUE` is captured after its transaction has
rolled back, in a transaction of its own; if that insert fails, the caller still gets the same refusal.

| Property under `openbank.lending.product-shadow` | Default | Meaning |
|---|---|---|
| `enabled` (`LENDING_PRODUCT_SHADOW_ENABLED`) | `true` | Runs the comparator. Capture, the erasure of amounts and the deletion of old rows go on when it is off |
| `every` (`LENDING_PRODUCT_SHADOW_EVERY`) | `5m` | Interval of the job |
| `batch-size`, `max-batches-per-run` | `200`, `10` | Inputs per batch and batches per run |
| `fact-retention` | `P30D` | Age at which captured amounts are erased, whatever the outcome |
| `evidence-retention` | `P180D` | How long a finished row is kept after its outcome. Under `P90D` the service refuses to boot: the rows are the evidence for a later switch |
| `verification.mode` | `disabled` | `openbao` verifies through Transit with the verify-only role `lending-ir-verify` (runbook 0027). `hmac` is for dev and test and refuses to boot in production |

Outcomes on the row, and `reason` of `openbank_product_shadow_not_comparable_total{consumer="lending"}`:

| Outcome | Meaning and action |
|---|---|
| `AGREED` | Same split per component, or both refused the amount. Amounts are erased at once |
| `DIVERGED` | The IR decided differently. `diverged_components` names the components; `DECISION` means one side refused, `OTHER_POSTING` that the IR moved money lending does not. Fires `ProductShadowDiverged`. Amounts are kept until retention |
| `PIN_UNKNOWN` | The loan was booked before the IR identity was pinned. Expected for old loans; never backfill it |
| `NO_IR` | The revision was published without IR |
| `PIN_INCOMPLETE` | The revision had an IR at origination but no complete signed identity (no signature, or a malformed field). The loan can never be compared. Find the revision in the service log and correct how it was published, so new loans are pinned. If the log names no revision, check the loan and queue rows: state `SIGNED` with this code means lending's own stored identity is damaged, not the catalog |
| `OUT_OF_SCOPE` | An installment repayment. It pays one named installment in full, due or not, and ignores the allocation order, so the IR rule has nothing to say about it. When these are the only repayments for a week, `ProductShadowOnlyOutOfScope` (info) says that no evidence accrues |
| `VERIFICATION_DISABLED` | `verification.mode` is `disabled`: nothing is compared |
| `VERIFICATION_FAILED` | The signature is not valid, or the catalog's revision is not the one the loan is pinned to. Investigate before anything else |
| `REVISION_UNAVAILABLE`, `VERIFIER_UNAVAILABLE` | The catalog or OpenBao did not answer, or lending could not log in to OpenBao. Retried, then `…_EXHAUSTED` |
| `TRANSIENT_FAILURE_EXHAUSTED`, `CLAIM_EXHAUSTED` | The comparator itself kept failing on the input (reason `processing_failed`); the service log names the exception class |
| `RULE_UNMAPPED`, `IR_FACT_UNSUPPORTED`, `IR_EVALUATION_FAILED` | The IR has no repayment rule, reads a fact lending does not supply, or could not be evaluated |
| `INPUT_UNKNOWN`, `FACTS_EXPIRED` | The stored input is unusable, or was erased before it was compared |

An input is attempted up to 16 times. The wait doubles from 10 minutes to at most 12 hours, so the last attempt
is about 5 days after the first. A run that dies or loses its lease (15 minutes) also uses up an attempt.
`compared` and `not_comparable` count an input once, when its row is finished; every earlier attempt counts in
`openbank_product_shadow_retried_total{reason}`. `openbank_product_shadow_persist_failed_total`,
`…_lost_lease_total` and `…_touch_failed_total` count outcomes that were not written, claims another run took
over, and lease renewals that failed.

None of the reasons counts as agreement. The job reports as workflow `lending-product-shadow`; the shared
alerts `ProductShadowStalled`, `ProductShadowComparedNothing`, `ProductShadowOnlyOutOfScope` and `ProductShadowDiverged` cover it by label.
`ProductShadowEvidenceLost` fires when an input ends `_EXHAUSTED` or `FACTS_EXPIRED`; `ProductShadowOutcomeNotWritten` when an
outcome was not written or a claim was lost and the process still runs 15 minutes later. `ProductShadowStalled`
can also mean that every attempt is being retried, not only that the job is dead.

An input that ended `_EXHAUSTED` can be compared again only while its amounts exist (`amount IS NOT NULL`), that
is until `fact-retention` (`P30D` from its capture) erases them. Without them it only ends as `INPUT_UNKNOWN`,
and a row that ended `FACTS_EXPIRED` can never be compared. There is no endpoint for this. It is a reviewed
database change, made after the cause is fixed and while no run is processing the queue: in
`lending_product_shadow_input` set `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` and clear
`claimed_at`, `claim_token`, `completed_at` and `outcome`, only on rows whose outcome ends in `_EXHAUSTED`.


## Independent review of a pending request

**Scope.** `lending.disburse`, `lending.collateralRegister`.

Distinguish disbursement from collateral registration. Check the loan and the exact operation against the submitted terms.

Use `/api/v1/lending/approvals/{id}/review` with the approval UUID from this service. The checker
needs a service role (`ROLE_LENDING_OFFICER`, `ROLE_ADMIN`), an interactive staff session with strong authentication
and a verified person identity. Both the account and the person must differ
from the human maker. The service authorizes GET with `lending.approval.read` and
PATCH with `lending.approval.decide`. The role alone cannot authorize either call.

1. Use GET to inspect one `PENDING` request. Verify the target and complete
   instruction in `approval.summary`. Stop if fields are missing, cut or masked.
2. In Admin MCP, `admin.approvals.lendingDisposition` prepares the vote. Its staff session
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
