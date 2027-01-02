// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.schedule

import com.openbank.anacredit.application.port.`in`.CaptureLoanExposuresUseCase
import com.openbank.anacredit.application.port.out.LoanBookPort
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException

/**
 * Captures the loan book of the month that just ended, on each of the first ten days of the next one.
 * Soon, because lending rebuilds a past date only as far as it keeps history; repeatedly, because a party
 * fix or a fixing can still arrive, and so can a fact that shows a loan the capture missed.
 */
@ApplicationScoped
class LoanBookCaptureScheduler(
    private val captures: CaptureLoanExposuresUseCase,
    private val loanBook: LoanBookPort,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
) {
    private val log = Logger.getLogger(LoanBookCaptureScheduler::class.java)
    private var liveness: WorkflowLivenessRecorder? = null

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (loanBook.enabled) liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    }

    @Scheduled(
        cron = "{openbank.anacredit.loan-book.cron:0 30 9 1-10 * ?}",
        timeZone = "Europe/Prague",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun captureLastMonth() {
        if (!loanBook.enabled) return
        val monthEnd = LocalDate.now(clock.withZone(AccountingClock.BANK_ZONE)).withDayOfMonth(1).minusDays(1)
        val capture = runCatching { captures.capture(monthEnd).capture }
            .onFailure { if (it !is CancellationException) liveness?.recordRun(WorkflowOutcome.Failed) }
            .getOrThrow()
        val unresolved = capture.exposures.count { it.gaps.isNotEmpty() }
        val dropped = capture.loanBookCount - capture.capturedFromBook
        liveness?.recordRun(
            succeeded = capture.exposures.size - unresolved,
            failedByReason = mapOf("unresolved" to unresolved, "dropped" to dropped),
        )
        if (capture.complete) {
            log.infof("Loan book of %s captured: %d loans", monthEnd, capture.loanBookCount)
        } else {
            log.warnf(
                "Loan book of %s is incomplete: %d loans on the book, %d not stored, %d unresolved",
                monthEnd,
                capture.loanBookCount,
                dropped,
                unresolved,
            )
        }
    }

    private companion object {
        const val WORKFLOW_NAME = "anacredit-loan-book-capture"

        /** The alert fires at twice this. A complete month is confirmed until the 10th, so a gap reaches 26 days. */
        val EXPECTED_INTERVAL: Duration = Duration.ofDays(14)
    }
}
