// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.scheduler

import com.openbank.interest.application.port.`in`.AccrualRunOutcome
import com.openbank.interest.application.port.`in`.AccrueInterestUseCase
import com.openbank.interest.application.port.out.CloseJobRunPort
import com.openbank.libs.close.CloseJobRun
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration

/**
 * Drives the daily interest accrual. One tick per day (cron in `openbank.interest.accrual.cron`)
 * posts a day's accrual for every ACTIVE interest-bearing account
 * ([AccrueInterestUseCase.accrueAll]). `SKIP` on concurrent execution means a slow run is never
 * doubled up, and the accrual itself is idempotent per `(account, date)`, so a retry (or a manual
 * `POST /accrue/all`) after a partial run only fills the gaps — never double-credits.
 *
 * This is the engine that was previously missing: `accrueAll` used to be a stub returning 0, so no
 * interest was ever accrued despite the rate/accrual/capitalization machinery all existing.
 */
@ApplicationScoped
class InterestAccrualScheduler(
    private val accrueInterestUseCase: AccrueInterestUseCase,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
    private val closeJobRuns: CloseJobRunPort,
) {
    private val log = Logger.getLogger(InterestAccrualScheduler::class.java)
    private val accountingClock = AccountingClock.bank(clock)
    private var liveness: WorkflowLivenessRecorder? = null

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") ev: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofDays(1))
    }

    @Scheduled(
        cron = "{openbank.interest.accrual-cron}",
        identity = "interest-daily-accrual",
        timeZone = InterestCloseJobs.SCHEDULE_ZONE,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun runDailyAccrual(): Uni<Void> {
        // The business date is the ledger's accounting day (ADR-0207: Europe/Prague), not the UTC
        // calendar date - a run at 00:30 Prague is still the UTC day before, and recording it there
        // would report a day the ledger has not even opened for this job.
        val date = accountingClock.today()
        log.infof("interest accrual tick starting for %s", date)
        // observed-by: the `interest-accrual` workflow-liveness gauge. `recordSuccess()` below runs on the
        // onItem path only, so a failed tick leaves
        // `openbank_workflow_last_success_age_seconds{workflow="interest-accrual"}` climbing and trips
        // ADR-0237's WorkflowLivenessStale at 2x the daily interval. Recovering the item is
        // deliberate rather than lazy: `accrueAll` is idempotent per (account, date), so the next tick (or a
        // manual re-run) fills the gap, and failing the Uni would buy nothing the gauge does not
        // already say. #5745 section C.
        return accrueInterestUseCase.accrueAllWithOutcome(date)
            .onItem().invoke { outcome ->
                log.infof("interest accrual for %s wrote %d accrual(s)", date, outcome.accrued)
                // Liveness means "the day's accrual completed", not "the tick ran": a tick that
                // could not read accounts or balances must keep the staleness alert climbing.
                // recordRun also counts the failed units by reason, so a run that skipped every
                // account (Dec 2026: 0 of 106 accrued, all balance reads 403) is visible as a skip
                // ratio, not only as a WARN line.
                liveness?.recordRun(
                    succeeded = outcome.accrued,
                    failedByReason = mapOf(
                        "accrual_failed" to outcome.failed,
                        "balance_unavailable" to outcome.unavailable,
                        "listing_failed" to if (outcome.listingFailed) 1 else 0,
                        "product_ir_refused" to outcome.irRefused,
                    ),
                )
                if (outcome.irRefused > 0) {
                    // ADR-0352 §9: a deterministic product-IR refusal accrues and posts nothing; it is reported
                    // as a refusal below, so the ledger holds the day (never closed over missing interest).
                    log.errorf(
                        "interest accrual for %s: %d account(s) REFUSED by the product IR (nothing accrued)",
                        date,
                        outcome.irRefused,
                    )
                }
                if (!outcome.complete) {
                    log.warnf(
                        "interest accrual for %s: %d account(s) FAILED, %d balance(s) UNAVAILABLE, " +
                            "listingFailed=%s - the day is reported as not complete",
                        date,
                        outcome.failed,
                        outcome.unavailable,
                        outcome.listingFailed,
                    )
                }
            }
            // ADR-0342: the evidence InterestCloseParticipationScheduler reports to the ledger. Only
            // a SUCCESSFUL run is recorded — a failed tick leaves the day unreported, so the ledger
            // holds it in CUTOFF instead of closing it without interest.
            .call { outcome ->
                closeJobRuns.record(
                    CloseJobRun(
                        businessDate = date,
                        job = InterestCloseJobs.ACCRUAL,
                        itemsProcessed = outcome.accrued,
                        journalsPosted = 0,
                        // Accounts that failed or could not be read accrued nothing: reported like a
                        // refusal so the day is held, not tied out over missing interest.
                        refused = refusedCount(outcome),
                        refusalReason = refusalReason(outcome),
                        completedAt = clock.instant(),
                    ),
                )
            }
            .onFailure().invoke { e -> log.errorf(e, "interest accrual for %s failed", date) }
            .onFailure().recoverWithNull()
            .replaceWithVoid()
    }

    /** Accounts that accrued nothing; a product-IR refusal is held the same way (ADR-0352 §9). */
    private fun refusedCount(outcome: AccrualRunOutcome): Int =
        outcome.failed + outcome.unavailable + outcome.irRefused + if (outcome.listingFailed) 1 else 0

    /** Why the day is held; a run held only by product-IR refusals says so explicitly. */
    private fun refusalReason(outcome: AccrualRunOutcome): String? = when {
        outcome.complete -> null
        outcome.irRefused > 0 && outcome.failed + outcome.unavailable == 0 && !outcome.listingFailed ->
            "$PRODUCT_IR_REFUSED: ${outcome.irRefused} account(s) refused by the product IR"
        else ->
            "ACCRUAL_INCOMPLETE: ${outcome.failed} failed, ${outcome.unavailable} unavailable, " +
                "${outcome.irRefused} product-IR refused, listingFailed=${outcome.listingFailed}"
    }

    private companion object {
        const val WORKFLOW_NAME = "interest-accrual"
        const val PRODUCT_IR_REFUSED = "PRODUCT_IR_REFUSED"
    }
}
