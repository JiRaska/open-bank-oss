// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.pension.application.port.out.ContractFundingDirectory
import com.openbank.pension.application.usecase.ContributionService
import com.openbank.pension.application.usecase.IncentiveService
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.YearMonth
import java.time.ZoneOffset

/**
 * The monthly state-incentive claim run and the subscription retry sweep (ADR-0334 S3).
 *
 * Both are `suspend fun`: a plain `@Scheduled` method runs on a bare executor thread with no
 * Vert.x context, and a `runBlocking` body around reactive I/O aborts with HR000068 having done
 * nothing (rules.yaml: scheduled_methods, #2148). `IncentiveClaimSchedulerCronIT` drives the REAL
 * cron from a test profile, because a direct call supplies the context the scheduler does not.
 *
 * Liveness (ADR-0237) is registered on [StartupEvent] — `@ApplicationScoped` is lazy — and recorded
 * separately for the claim run and the subscription sweep.
 */
@ApplicationScoped
class IncentiveClaimScheduler(
    private val incentives: IncentiveService,
    private val contributions: ContributionService,
    private val directory: ContractFundingDirectory,
    private val domainMetrics: DomainMetrics,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(IncentiveClaimScheduler::class.java)

    private var claimLiveness: WorkflowLivenessRecorder? = null
    private var sweepLiveness: WorkflowLivenessRecorder? = null

    fun registerLiveness(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        claimLiveness = domainMetrics.registerWorkflowLiveness(CLAIM_WORKFLOW, CLAIM_INTERVAL)
        sweepLiveness = domainMetrics.registerWorkflowLiveness(SWEEP_WORKFLOW, SWEEP_INTERVAL)
    }

    /** Claims the month that has just closed. Re-running it is harmless (claims are unique per period). */
    @Suppress("TooGenericExceptionCaught") // Keep regular job failures logged and visible to liveness.
    @Scheduled(
        cron = "\${openbank.pension.incentive-claim-cron:0 0 4 5 * ?}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "pension-incentive-claims",
    )
    suspend fun monthlyClaims() {
        val period = YearMonth.now(clock.withZone(ZoneOffset.UTC)).minusMonths(1)
        var filed = 0
        val result = try {
            incentives.runMonthlyClaims(period) { filed++ }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            claimLiveness?.recordRun(succeeded = filed, failedByReason = mapOf("filing_aborted" to 1))
            log.error("monthly incentive claim run failed", failure)
            return
        }
        // Generated claims are still pending. Count only completed batches and blocked filing formats.
        claimLiveness?.recordRun(
            succeeded = result.batches.size,
            failedByReason = mapOf("unfiled_format" to result.unfiledFormats.size),
        )
        log.infof(
            "incentive claims for %s: %d created, %d batch(es) filed, unfiled formats %s",
            period,
            result.claimsCreated,
            result.batches.size,
            result.unfiledFormats,
        )
    }

    @Suppress("TooGenericExceptionCaught") // Record partial progress when discovery fails mid-sweep.
    @Scheduled(
        cron = "\${openbank.pension.subscription-sweep-cron:0 */15 * * * ?}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "pension-subscription-sweep",
    )
    suspend fun subscriptionSweep() {
        var placed = 0
        var failed = 0
        var discoveryFailed = 0
        try {
            contributions.sweepMissingSubscriptions(directory.fundable().map { it.contractId }) { success ->
                if (success) placed++ else failed++
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            discoveryFailed = 1
            log.error("subscription sweep failed", failure)
        }
        sweepLiveness?.recordRun(
            succeeded = placed,
            failedByReason = mapOf("subscription" to failed, "discovery" to discoveryFailed),
        )
        if (placed > 0) log.infof("placed %d missing subscription order(s)", placed)
    }

    private companion object {
        const val CLAIM_WORKFLOW = "pension-incentive-claims"
        const val SWEEP_WORKFLOW = "pension-subscription-sweep"
        const val CLAIM_INTERVAL_DAYS = 31L
        const val SWEEP_INTERVAL_MINUTES = 15L
        val CLAIM_INTERVAL: Duration = Duration.ofDays(CLAIM_INTERVAL_DAYS)
        val SWEEP_INTERVAL: Duration = Duration.ofMinutes(SWEEP_INTERVAL_MINUTES)
    }
}
