// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.schedule

import com.openbank.ledger.application.port.`in`.AccountingDayUseCase
import com.openbank.ledger.application.port.`in`.CloseParticipationUseCase
import com.openbank.ledger.application.port.`in`.OpenAccountingDayCommand
import com.openbank.ledger.application.port.`in`.TransitionAccountingDayCommand
import com.openbank.ledger.application.port.out.AccountingDayRepository
import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.application.usecase.CloseParticipantsConfig
import com.openbank.ledger.domain.model.AccountingDayRecord
import com.openbank.ledger.domain.model.AccountingDayStatus
import com.openbank.ledger.domain.model.CloseParticipantsPendingException
import com.openbank.ledger.domain.model.TieOutRunStatus
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import com.openbank.libs.security.sanitizeForLog
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * Drives the accounting-day lifecycle automatically (ADR-0207 increment 2).
 *
 * Increment 1 shipped the state machine (`OPEN → CUTOFF → TIED_OUT → LOCKED`), the operator
 * surface and the day lock in shadow mode — and deliberately left days **operator-opened**. The
 * measured consequence on the live cluster (2026-08-07): `ledger_accounting_day` had zero rows
 * while postings flowed, so every day-lock decision was `no_day_record` and the shadow counter
 * `openbank_ledger_day_lock_decisions_total{outcome="would_refuse"}` could never fire — the
 * evidence gate for enforcement was structurally vacuous. A lock whose calendar nobody maintains
 * measures nothing; this scheduler is what makes the calendar real, and therefore what makes
 * flipping `openbank.ledger.day-lock.mode` to `enforce` an evidence-backed step instead of a leap.
 *
 * Each tick reconciles persisted day state toward what the [AccountingClock] says is true:
 *
 * 1. **Open** the current accounting day if it has no row, then backfill any gap since the
 *    latest known row (oldest first, bounded per tick like [TieOutScheduler]'s catch-up). On the
 *    very first tick ever there is no anchor and only the current day is opened — history before
 *    the scheduler existed is deliberately not fabricated: the day lock treats a day with no row
 *    as not-refusable in every mode, which is exactly right for days that predate the calendar.
 * 2. **`OPEN → CUTOFF`** for every open day the accounting clock has moved past. The current day
 *    stays OPEN.
 * 3. **`CUTOFF → TIED_OUT`** for a day whose *latest* tie-out run is OK **and** ran after the
 *    day's cutoff — evidence recorded before the day stopped moving proves nothing about its
 *    final figures. In the normal cadence this holds by construction: a day goes CUTOFF at the
 *    first tick after midnight, [TieOutScheduler] checks it at 06:00, and this scheduler advances
 *    it within [Scheduled] cadence of that. A BREAK or ERROR run leaves the day in CUTOFF, where
 *    the stuck gauge below makes it visible.
 * 4. **`TIED_OUT → LOCKED` is not automated here.** Locking is the statement/period-close act
 *    (ADR-0035/ADR-0096 territory), not a timer's: a day becomes evidence when downstream close
 *    processes have consumed it, which this scheduler cannot know. Operator-driven until that
 *    wiring exists.
 *
 * Every step is idempotent and per-day failures are contained: one day failing to transition is
 * logged and counted, the rest of the tick proceeds. The whole tick runs under [ClusterLock] for
 * the same reason [TieOutScheduler] does (#1201): an Argo Rollouts canary window runs two pods
 * whose ticks would otherwise both reconcile — the transitions are individually race-safe
 * (version-guarded UPDATE + unique business date), so the lock is about noise, not correctness.
 *
 * **Stuck-CUTOFF visibility.** ADR-0207's Consequences name the new failure mode this scheduler
 * introduces: a day stuck in CUTOFF because its tie-out never passed blocks that day's postings
 * once the lock enforces — so the ADR makes detection a precondition of enforcement.
 * `openbank.ledger.accounting_day.stuck_cutoff_days` gauges how many days have sat in CUTOFF
 * longer than the configured threshold; the paired PrometheusRule
 * (`openbank-infra/gitops/components/observability/prometheus-rules-accounting-day.yaml`) alerts
 * on it being non-zero. Normal residence in CUTOFF is ~6h (midnight tick → 06:00 tie-out), so
 * the default threshold of 8h means "the 06:00 run did not deliver an OK verdict".
 *
 * The count alone cannot tell a SECOND stuck day from the first (#11680: 2026-07-31 held
 * the count at 1 for weeks, so any other day that got stuck would have changed nothing a rule
 * could see). `openbank.ledger.accounting_day.stuck_cutoff_age_seconds` therefore publishes one
 * series per stuck day, labelled `business_date`, and the rule alerts per series. Cardinality is
 * bounded by the stuck days themselves; a day that leaves CUTOFF drops its row on the next tick.
 * On a cold pod the family is ABSENT (no rows) until the first tick, never a sentinel value.
 */
@ApplicationScoped
class AccountingDayScheduler(
    private val accountingDayRepository: AccountingDayRepository,
    private val tieOutRunRepository: TieOutRunRepository,
    private val accountingDayUseCase: AccountingDayUseCase,
    private val accountingClock: AccountingClock,
    private val clusterLock: ClusterLock,
    @ConfigProperty(name = "openbank.ledger.accounting-day.max-catchup-days", defaultValue = "7")
    private val maxCatchUpDays: Int,
    @ConfigProperty(name = "openbank.ledger.accounting-day.stuck-cutoff-hours", defaultValue = "8")
    private val stuckCutoffHours: Long,
) {
    private val log: Logger = Logger.getLogger(AccountingDayScheduler::class.java)

    // Field-injected to keep the constructor under detekt's LongParameterList threshold, the
    // same shape as LoanStageEventConsumer and McpEndpoint.
    @Inject
    lateinit var domainMetrics: DomainMetrics

    @Inject
    lateinit var meterRegistry: MeterRegistry

    @Inject
    lateinit var tieOutScheduler: TieOutScheduler

    @Inject
    lateinit var closeParticipation: CloseParticipationUseCase

    @Inject
    lateinit var closeParticipantsConfig: CloseParticipantsConfig

    @Inject
    var journalWatermark: com.openbank.ledger.infrastructure.persistence.repository.JournalReadWatermark? = null

    // Nullable, not `lateinit` — a money-path job must never fail because its observability
    // wiring was not initialised (same reasoning as TieOutScheduler).
    private var liveness: WorkflowLivenessRecorder? = null

    /**
     * Updated every tick; read by the gauge. Starts at zero, which is also the boot state — the
     * alert rule tolerates that window because the stuck condition, if real, is re-published on
     * the next tick (minutes), while the alert's `for:` is longer.
     */
    private val stuckCutoffDays = AtomicInteger(0)

    /** One row per stuck day; null until startup registered it (never fails the tick). */
    private var stuckCutoffAge: MultiGauge? = null

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") ev: StartupEvent) {
        // A switched-off job registers no heartbeat (ScheduleSwitch): it cannot run, so a seeded
        // age would only grow until WorkflowLivenessStale fired on an instance that runs without it.
        if (!ScheduleSwitch.isOff(CRON_PROPERTY)) {
            liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
        }
        Gauge.builder(STUCK_GAUGE, stuckCutoffDays) { it.get().toDouble() }
            .description(
                "Accounting days sitting in CUTOFF longer than the configured threshold — the " +
                    "tie-out never delivered an OK verdict for them (ADR-0207). Non-zero pages.",
            )
            .strongReference(true)
            .register(meterRegistry)
        stuckCutoffAge = MultiGauge.builder(STUCK_AGE_GAUGE)
            .description(
                "Seconds each stuck accounting day (label business_date) had spent in CUTOFF at the " +
                    "last reconcile tick — one series per day past the threshold (ADR-0207).",
            )
            .register(meterRegistry)
    }

    // `suspend`, never `runBlocking` (#2187/#2148): a plain @Scheduled method runs on a bare
    // executor-thread with no Vert.x context and the first reactive call dies with HR000068.
    // The cron is a config expression so LedgerSchedulerVertxContextIT can shrink it and drive
    // the REAL scheduler dispatch — a direct call supplies the context the scheduler does not.
    @Scheduled(
        cron = "{openbank.ledger.accounting-day.cron:0 */15 * * * ?}",
        timeZone = "Europe/Prague",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun reconcile() {
        @Suppress("TooGenericExceptionCaught")
        val run = try {
            clusterLock.tryRunExclusively(JOB_NAME) {
                val today = accountingClock.today()
                val progress = ReconcileRun()
                openMissingDays(today, progress)
                cutOverPastDays(today, progress)
                tieOutEligibleDays(progress)
                publishStuckCutoff()
                progress
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        if (run == null) {
            log.debugf("Accounting-day reconcile: another pod holds this tick's lock — skipping")
            return
        }
        liveness?.recordRun(
            succeeded = run.changed,
            failedByReason = mapOf(
                "reconcile_step" to run.failed,
                "participant_hold" to run.participantHolds,
            ),
        )
    }

    private class ReconcileRun {
        var changed = 0
        var failed = 0
        var participantHolds = 0
    }

    /**
     * Ensure a row exists for [today] and for every day between the latest known row and today,
     * oldest first, bounded by [maxCatchUpDays] per tick (forward progress on a long gap, same
     * shape as [TieOutScheduler.catchUpDates]). First tick ever: open [today] only.
     */
    private suspend fun openMissingDays(today: LocalDate, run: ReconcileRun) {
        val latest = accountingDayRepository.findLatest()
        val toOpen: List<LocalDate> = if (latest == null) {
            listOf(today)
        } else {
            generateSequence(latest.businessDate.plusDays(1)) { it.plusDays(1) }
                .takeWhile { it <= today }
                .take(maxCatchUpDays)
                .toList()
        }
        if (latest != null && toOpen.size == maxCatchUpDays && toOpen.last() < today) {
            log.warnf(
                "Accounting-day reconcile: gap since %s exceeds %d days — opening oldest-first, " +
                    "the remainder heals on subsequent ticks",
                latest.businessDate,
                maxCatchUpDays,
            )
        }
        toOpen.forEach { date ->
            runStep(run, "open", date) {
                accountingDayUseCase.open(OpenAccountingDayCommand(businessDate = date, openedBy = SYSTEM_ACTOR))
                log.infof("Accounting day %s opened by scheduler", date)
                run.changed++
            }
        }
    }

    /** Every OPEN day the clock has moved past goes to CUTOFF; the current day stays OPEN. */
    private suspend fun cutOverPastDays(today: LocalDate, run: ReconcileRun) {
        accountingDayRepository.findInStatus(AccountingDayStatus.OPEN)
            .filter { it.businessDate < today }
            .forEach { day ->
                runStep(run, "cutoff", day.businessDate) {
                    accountingDayUseCase.transition(
                        TransitionAccountingDayCommand(
                            businessDate = day.businessDate,
                            to = AccountingDayStatus.CUTOFF,
                            transitionedBy = SYSTEM_ACTOR,
                        ),
                    )
                    log.infof("Accounting day %s cut off (accounting clock has moved past it)", day.businessDate)
                    run.changed++
                }
            }
    }

    /**
     * Advance CUTOFF days whose latest tie-out verdict is OK and was recorded after the cutoff.
     * The runAt-after-cutoff requirement is what makes TIED_OUT mean something: a verdict
     * produced while the day could still change is a snapshot, not evidence.
     */
    private suspend fun tieOutEligibleDays(reconcileRun: ReconcileRun) {
        val reRunBudget = AtomicInteger(maxCatchUpDays)
        accountingDayRepository.findInStatus(AccountingDayStatus.CUTOFF).forEach { day ->
            runStep(reconcileRun, "tie-out", day.businessDate) {
                val cutoffAt = day.cutoffAt ?: return@runStep
                val run = tieOutRunRepository.findLatestFor(day.businessDate)
                if (needsFreshRun(day.businessDate, cutoffAt, run)) {
                    requestTieOut(day.businessDate, cutoffAt, reRunBudget)
                    return@runStep
                }
                val okRun = run?.takeIf {
                    it.status == TieOutRunStatus.OK && it.startedAt?.isBefore(cutoffAt) == false
                }
                if (okRun != null) {
                    if (participantsAllowTieOut(day.businessDate)) {
                        accountingDayUseCase.transition(
                            TransitionAccountingDayCommand(
                                businessDate = day.businessDate,
                                to = AccountingDayStatus.TIED_OUT,
                                transitionedBy = SYSTEM_ACTOR,
                            ),
                        )
                        log.infof(
                            "Accounting day %s tied out (tie-out run %s at %s)",
                            day.businessDate,
                            okRun.status,
                            okRun.runAt,
                        )
                        reconcileRun.changed++
                    } else {
                        reconcileRun.participantHolds++
                    }
                }
            }
        }
    }

    /**
     * ADR-0342 D3: a CUTOFF day ties out only when every declared day-close participant has a
     * record for it that is not a refusal (RAN, SKIPPED, or an operator WAIVED). A REFUSED report
     * means the work was not posted, so it holds the day exactly like no report at all. In `shadow` the verdict is
     * counted and logged and the day moves anyway; in `enforce` the day stays in CUTOFF, where the
     * stuck-CUTOFF gauge above pages after the threshold and the waiver is the operator's way out.
     */
    private suspend fun participantsAllowTieOut(date: LocalDate): Boolean {
        val mode = closeParticipantsConfig.participantsMode()
        if (mode == CloseParticipantsConfig.MODE_OFF) return true
        val completeness = closeParticipation.completeness(date)
        val outcome = when {
            completeness.complete -> "complete"
            mode == CloseParticipantsConfig.MODE_ENFORCE -> "held"
            else -> "would_hold"
        }
        meterRegistry.counter(PARTICIPANTS_DECISIONS, "outcome", outcome, "mode", mode).increment()
        if (!completeness.complete) {
            val consequence = if (outcome == "held") HELD_TEXT else SHADOW_TEXT
            log.warnf(
                "Accounting day %s: tie-out is OK but day-close participant(s) %s have not reported " +
                    "(missing) or were refused - missing=%s refused=%s - %s",
                date,
                completeness.pending.sorted().toString().sanitizeForLog(),
                completeness.missing.sorted().toString().sanitizeForLog(),
                completeness.refused.sorted().toString().sanitizeForLog(),
                consequence,
            )
        }
        return completeness.complete || mode != CloseParticipantsConfig.MODE_ENFORCE
    }

    /**
     * A CUTOFF day has no verdict recorded at/after its cutoff. A run that PREDATES the cutoff
     * can never be superseded by [TieOutScheduler]'s daily catch-up (it only moves forward past
     * the latest `as_of`), so a day cut off late — e.g. opened and cut off by an operator weeks
     * after its business date — would sit in CUTOFF forever. With no run at all, the normal
     * 06:00 path gets the stuck-cutoff window to deliver first, so the cadence is unchanged.
     * A post-cutoff verdict of any status (BREAK/ERROR included) stops re-requests: those stay
     * visible through the stuck gauge, never through a re-run loop.
     */
    private suspend fun needsFreshRun(
        date: LocalDate,
        cutoffAt: Instant,
        run: com.openbank.ledger.domain.model.TieOutRunRecord?,
    ): Boolean {
        val lastStarted = run?.startedAt
        val stale = if (lastStarted == null) {
            cutoffAt.isBefore(accountingClock.instant().minus(Duration.ofHours(stuckCutoffHours)))
        } else {
            lastStarted.isBefore(cutoffAt)
        }
        if (stale) return true
        if (run == null) return false
        if (run.startedAt == null || run.journalCount == null || run.journalFingerprint == null) return true
        if (closeParticipantsConfig.participantsMode() != CloseParticipantsConfig.MODE_OFF) {
            val workAt = closeParticipation.completeness(date).lastWorkReportAt
            if (workAt?.isAfter(run.startedAt) == true) return true
        }
        return journalWatermark?.populationThrough(date)?.let {
            it.count != run.journalCount || it.fingerprint != run.journalFingerprint
        } == true
    }

    /** Bounded per tick by [maxCatchUpDays]; the day transitions on the next tick that sees the verdict. */
    private suspend fun requestTieOut(date: LocalDate, cutoffAt: Instant, budget: AtomicInteger) {
        if (budget.getAndDecrement() <= 0) return
        log.infof("Accounting day %s has no tie-out verdict after its cutoff %s — requesting one", date, cutoffAt)
        tieOutScheduler.runTieOutFor(date)
    }

    /** Re-publish the count of days sitting in CUTOFF longer than the threshold. */
    private suspend fun publishStuckCutoff() {
        val now = accountingClock.instant()
        val threshold = now.minus(Duration.ofHours(stuckCutoffHours))
        val stuck = accountingDayRepository.findInStatus(AccountingDayStatus.CUTOFF)
            .filter { day -> day.cutoffAt?.isBefore(threshold) == true }
        stuckCutoffDays.set(stuck.size)
        stuckCutoffAge?.register(
            stuck.map { day ->
                MultiGauge.Row.of(
                    Tags.of(BUSINESS_DATE_TAG, day.businessDate.toString()),
                    Duration.between(day.cutoffAt, now).seconds.toDouble(),
                )
            },
            true,
        )
        stuck.forEach { day: AccountingDayRecord ->
            log.warnf(
                "Accounting day %s has been in CUTOFF since %s (over %dh) — no OK tie-out run " +
                    "recorded after its cutoff; the daily tie-out re-checks it at 06:00, so a " +
                    "persisting WARN means that re-check found a BREAK or ERROR — investigate",
                day.businessDate,
                day.cutoffAt,
                stuckCutoffHours,
            )
        }
    }

    /**
     * One reconcile step for one day: failures are logged and contained so a single bad day
     * cannot stop the calendar for every other day. Racing pods and operator actions surface
     * here as conflicts, which the next tick resolves by re-reading state.
     */
    @Suppress("TooGenericExceptionCaught") // scheduler must survive any infra failure per tick
    private suspend fun runStep(run: ReconcileRun, step: String, date: LocalDate, block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (held: CloseParticipantsPendingException) {
            run.participantHolds++
            meterRegistry.counter(PARTICIPANTS_DECISIONS, "outcome", "held", "mode", "enforce").increment()
            log.warnf(
                "Accounting day %s: a participant report landed during the tie-out - %s; day stays in CUTOFF",
                date,
                held.message.sanitizeForLog(),
            )
        } catch (ex: Exception) {
            run.failed++
            log.errorf(
                ex,
                "Accounting-day reconcile step '%s' failed for %s: %s",
                step,
                date,
                ex.message.sanitizeForLog(),
            )
        }
    }

    internal companion object {
        const val JOB_NAME = "ledger.accounting-day"

        /** ADR-0160 mechanism 3 workflow tag — stable, low-cardinality. */
        const val WORKFLOW_NAME = "ledger-accounting-day"

        /** The property this job's `@Scheduled` cron expression reads. */
        const val CRON_PROPERTY = "openbank.ledger.accounting-day.cron"

        const val STUCK_GAUGE = "openbank.ledger.accounting_day.stuck_cutoff_days"

        const val STUCK_AGE_GAUGE = "openbank.ledger.accounting_day.stuck_cutoff_age_seconds"

        const val BUSINESS_DATE_TAG = "business_date"

        private const val HELD_TEXT = "day stays in CUTOFF until they report RAN or are waived"
        private const val SHADOW_TEXT = "shadow, moving on"

        /** ADR-0342 D3 decision counter: outcome = complete | would_hold | held. */
        const val PARTICIPANTS_DECISIONS = "openbank.ledger.close.participants.decisions"

        /**
         * Actor recorded on scheduler-driven transitions. Distinct from any JWT principal so an
         * audit read can tell automation from an operator at a glance.
         */
        const val SYSTEM_ACTOR = "system:accounting-day-scheduler"

        /** The schedule interval the liveness gauge declares (sentinel fires at 2x this). */
        val EXPECTED_INTERVAL: Duration = Duration.ofMinutes(15)
    }
}
