// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.statecontribution

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.pension.application.usecase.IncentiveService
import com.openbank.pension.application.usecase.StateContributionReturnService
import com.openbank.pension.domain.statecontribution.CzStateContributionCalendar
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

/**
 * The daily CZ state-contribution deadline job (ZDPS §16(2), §18; #12382):
 *
 * 1. files every PENDING claim whose quarter has closed. The S3 monthly run already does this on
 *    the 5th, so this is the retry inside the filing month: a quarter missed on the 5th is still
 *    filed before the deadline at month end;
 * 2. files the monthly return report while any return is DUE (§18(4), due by the 10th); a later
 *    filing is logged as late;
 * 3. publishes the deadline check as gauges, so an alert can fire on a missed deadline:
 *    `openbank_pension_state_contribution_deadline_breaches{kind=…}` — absent until the first check.
 *
 * `suspend fun` (rules.yaml: scheduled_methods); `StateContributionDeadlineSchedulerCronIT` drives
 * the real cron. Liveness is registered on [StartupEvent] and tracks each deadline pass.
 */
@ApplicationScoped
class StateContributionDeadlineScheduler(
    private val incentives: IncentiveService,
    private val returns: StateContributionReturnService,
    private val domainMetrics: DomainMetrics,
    private val registry: MeterRegistry,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(StateContributionDeadlineScheduler::class.java)
    private var liveness: WorkflowLivenessRecorder? = null
    private val pastFiling = AtomicInteger()
    private val pastPayment = AtomicInteger()
    private val returnsOverdue = AtomicInteger()

    @Volatile
    private var gaugesPublished = false

    fun register(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW, INTERVAL)
    }

    /**
     * The breach gauges are registered on the FIRST completed check, not at startup: registered at
     * boot they read 0 — "no deadline missed" — for up to a day on every fresh pod, a claim the
     * service had not measured. Absent until measured; the job's liveness covers "never ran".
     */
    private fun publishGauges() {
        if (gaugesPublished) return
        registry.gauge(METRIC, listOf(io.micrometer.core.instrument.Tag.of("kind", "claim_filing")), pastFiling)
        registry.gauge(METRIC, listOf(io.micrometer.core.instrument.Tag.of("kind", "claim_payment")), pastPayment)
        registry.gauge(METRIC, listOf(io.micrometer.core.instrument.Tag.of("kind", "return_due")), returnsOverdue)
        gaugesPublished = true
    }

    @Scheduled(
        cron = "\${openbank.pension.state-contribution.cz.deadline-cron:0 30 5 * * ?}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "pension-state-contribution-deadlines",
    )
    suspend fun daily() {
        val progress = FilingProgress()
        runCatching { runOnce(LocalDate.now(clock.withZone(ZoneOffset.UTC)), progress) }
            .onSuccess { recordOutcome(progress) }
            .onFailure {
                if (it is CancellationException) throw it
                recordOutcome(progress, passFailed = 1)
                log.error("state contribution deadline job failed", it)
            }
    }

    private fun recordOutcome(progress: FilingProgress, passFailed: Int = 0) {
        liveness?.recordRun(
            succeeded = progress.filed,
            failedByReason = mapOf("unfiled_format" to progress.unfiled, "pass_failed" to passFailed),
        )
    }

    /** One pass; public so a test can drive it with a chosen date. */
    suspend fun runOnce(today: LocalDate) = runOnce(today, FilingProgress())

    private class FilingProgress {
        var filed = 0
        var unfiled = 0
    }

    private suspend fun runOnce(today: LocalDate, progress: FilingProgress) {
        val (filed, unfiled) = incentives.submitPending { progress.filed++ }
        progress.unfiled = unfiled.size
        if (filed.isNotEmpty()) log.infof("filed %d claim batch(es); unfiled formats %s", filed.size, unfiled)
        val month = YearMonth.from(today)
        returns.fileReturnReport(month) { progress.filed++ }.forEach { report ->
            if (today.isAfter(CzStateContributionCalendar.returnReportDeadline(month))) {
                log.warnf(
                    "%s return report %s for %s filed after the 10th (ZDPS §18(4))",
                    report.total.currency.code,
                    report.id,
                    month,
                )
            }
        }
        val d = returns.deadlines(today)
        pastFiling.set(d.claimsPastFilingDeadline)
        pastPayment.set(d.claimsPastExpectedPayment)
        returnsOverdue.set(d.returnsOverdue)
        publishGauges()
        if (d.claimsPastFilingDeadline + d.claimsPastExpectedPayment + d.returnsOverdue > 0) {
            log.errorf("state contribution deadlines missed: %s", d)
        }
    }

    private companion object {
        const val WORKFLOW = "pension-state-contribution-deadlines"
        const val METRIC = "openbank_pension_state_contribution_deadline_breaches"
        val INTERVAL: Duration = Duration.ofDays(1)
    }
}
