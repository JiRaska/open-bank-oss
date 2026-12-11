// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.scheduler

import com.openbank.interest.application.port.`in`.CapitalizationRunOutcome
import com.openbank.interest.application.port.`in`.CapitalizeInterestUseCase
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
 * Drives the monthly interest capitalization. One tick per month (cron in
 * `openbank.interest.capitalization-cron`, `0 0 2 1 * ?` — 02:00 on the 1st) capitalizes every
 * `(account, product)` with a pending `ACCRUING` set up to today ([CapitalizeInterestUseCase.capitalizeAll]).
 * `SKIP` on concurrent execution means a slow run is never doubled up; each per-pair capitalization
 * claims its accruals `ACCRUING → CAPITALIZING` under a ledger idempotency key, so a retry (or a manual
 * `POST /capitalize/all`) after a partial run only finishes the pairs that were still pending.
 *
 * This is the engine that was previously missing: `capitalizeAll` used to be a stub returning 0, so no
 * interest was ever capitalized — and therefore no withholding tax was ever assembled or remitted
 * (issue #999), despite the accrual, capitalization, withholding and remittance machinery all existing.
 * It mirrors [InterestAccrualScheduler], one rung later in the lifecycle.
 */
@ApplicationScoped
class InterestCapitalizationScheduler(
    private val capitalizeInterestUseCase: CapitalizeInterestUseCase,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
    private val closeJobRuns: CloseJobRunPort,
) {
    private val log = Logger.getLogger(InterestCapitalizationScheduler::class.java)
    private val accountingClock = AccountingClock.bank(clock)
    private var liveness: WorkflowLivenessRecorder? = null

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") ev: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofHours(APPROX_MONTHLY_HOURS))
    }

    @Scheduled(
        cron = "{openbank.interest.capitalization-cron}",
        identity = "interest-monthly-capitalization",
        timeZone = InterestCloseJobs.SCHEDULE_ZONE,
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun runMonthlyCapitalization(): Uni<Void> {
        // Business date = the ledger's accounting day (ADR-0207, Europe/Prague), not the UTC date.
        val toDate = accountingClock.today()
        log.infof("interest capitalization tick starting up to %s", toDate)
        // observed-by: the `interest-capitalization` workflow-liveness gauge. `recordSuccess()` below runs on the
        // onItem path only, so a failed tick leaves
        // `openbank_workflow_last_success_age_seconds{workflow="interest-capitalization"}` climbing and trips
        // ADR-0237's WorkflowLivenessStale at 2x the monthly interval. Recovering the item is
        // deliberate rather than lazy: `capitalizeAll` is idempotent per (account, period), so the next tick (or a
        // manual re-run) fills the gap, and failing the Uni would buy nothing the gauge does not
        // already say. #5745 section C.
        return capitalizeInterestUseCase.capitalizeAllWithOutcome(toDate)
            .onItem().invoke { outcome ->
                log.infof("interest capitalization up to %s capitalized %d pair(s)", toDate, outcome.capitalized)
                if (outcome.refusedClosedDay > 0) {
                    log.warnf(
                        "interest capitalization up to %s: %d posting(s) refused — accounting day closed",
                        toDate,
                        outcome.refusedClosedDay,
                    )
                }
                if (outcome.irRefused > 0) {
                    // ADR-0352 §9: a deterministic product-IR refusal posts nothing; it is reported as a
                    // refusal below, so the ledger holds the day (never closed over missing interest).
                    log.errorf(
                        "interest capitalization up to %s: %d pair(s) REFUSED by the product IR (not posted)",
                        toDate,
                        outcome.irRefused,
                    )
                }
                if (outcome.failed > 0) {
                    log.warnf(
                        "interest capitalization up to %s: %d pair(s) FAILED for reasons other than a closed day " +
                            "- the day is reported as not complete",
                        toDate,
                        outcome.failed,
                    )
                }
                // Liveness only for a complete run: recording it unconditionally reported a run whose
                // every pair failed (ledger down, posting refused) as a healthy capitalization.
                liveness?.recordRun(
                    succeeded = outcome.capitalized,
                    failedByReason = mapOf(
                        "refused_closed_day" to outcome.refusedClosedDay,
                        "capitalization_failed" to outcome.failed,
                        "product_ir_refused" to outcome.irRefused,
                    ),
                )
            }
            // ADR-0342 D4: one journal per capitalized pair; closed-day refusals become a REFUSED
            // day-close outcome on the ledger's day-end page instead of only this WARN.
            .call { outcome ->
                closeJobRuns.record(
                    CloseJobRun(
                        businessDate = toDate,
                        job = InterestCloseJobs.CAPITALIZATION,
                        itemsProcessed = outcome.capitalized,
                        journalsPosted = outcome.capitalized,
                        // A pair that FAILED (not a closed-day 409) posted no interest either, so it is
                        // reported exactly like a refusal: a non-RAN outcome that holds the day. The
                        // reason says which it was.
                        refused = outcome.refusedClosedDay + outcome.failed + outcome.irRefused,
                        refusalReason = refusalReason(outcome),
                        completedAt = clock.instant(),
                    ),
                )
            }
            .onFailure().invoke { e -> log.errorf(e, "interest capitalization up to %s failed", toDate) }
            .onFailure().recoverWithNull()
            .replaceWithVoid()
    }

    /**
     * Completes stranded claims on a SHORT clock, independently of the monthly capitalization.
     *
     * A claim is taken in its own committed transaction and only released by a successful ledger
     * post plus the local commit; if the post fails, the `(account, product)` pair is frozen until
     * something completes it. Recovery therefore cannot ride on [runMonthlyCapitalization] — that
     * fires once a month, so a claim stranded on the 2nd stays stranded for thirty days. In sandbox
     * it was seven weeks and 124 accruals, visible only as a WARN (#10404).
     *
     * Bounded by construction: it touches ONLY sets a previous attempt already claimed, starts no
     * new capitalization, and replaying one is idempotent by the ledger's `(account, product,
     * periodTo)` key. A run with nothing outstanding is a single indexed query.
     *
     * `suspend`-free by design: this returns the `Uni` for Quarkus to subscribe, the same shape as
     * the monthly tick above — a plain `@Scheduled` method carries no Vert.x context, so a
     * `runBlocking` around reactive Panache here would throw `HR000068` and the sweep would silently
     * never run (CLAUDE.md).
     */
    @Scheduled(
        every = "{openbank.interest.claim-recovery-interval}",
        identity = "interest-capitalization-claim-recovery",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun recoverStrandedClaims(): Uni<Void> = capitalizeInterestUseCase.recoverOutstandingClaims()
        .onItem().invoke { count ->
            if (count > 0) {
                log.warnf("capitalization claim recovery completed %d stranded claim(s)", count)
            }
        }
        .onFailure().invoke { e -> log.errorf(e, "capitalization claim recovery sweep failed") }
        .onFailure().recoverWithItem(0)
        .replaceWithVoid()

    /** Why the day is held; a product-IR refusal is held like a failure, with its own reason (ADR-0352 §9). */
    private fun refusalReason(outcome: CapitalizationRunOutcome): String? = when {
        outcome.complete -> null
        outcome.refusedClosedDay + outcome.failed == 0 ->
            "PRODUCT_IR_REFUSED: ${outcome.irRefused} pair(s) refused by the product IR"
        else ->
            "CAPITALIZATION_INCOMPLETE: ${outcome.refusedClosedDay} closed-day refusal(s), " +
                "${outcome.failed} pair(s) failed, ${outcome.irRefused} product-IR refused"
    }

    private companion object {
        const val APPROX_MONTHLY_HOURS = 720L
        const val WORKFLOW_NAME = "interest-capitalization"
    }
}
