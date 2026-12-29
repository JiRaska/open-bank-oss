// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.scheduler

import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.PaymentEndMetricsPort
import com.openbank.domestic.application.workflow.DomesticPaymentActivitiesImpl
import com.openbank.domestic.application.workflow.DomesticPaymentRuns
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import io.temporal.client.WorkflowClient
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Ends a VALIDATED payment whose workflow run FAILED before the payment was sent.
 *
 * `submitScheme` has ten minutes. If no worker is there for that long, or one dies during the last attempt, the
 * activity times out, the run fails, and nothing else would pick the payment up. A step added to the workflow
 * could not be replayed by a worker of the previous version, so this is done beside it.
 *
 * It is safe because sending needs the dispatch claim, which only a VALIDATED payment without a claim can get.
 * The rejection is written under the same row lock and only without a claim, so an attempt that is somehow still
 * running can no longer send afterwards. How it is rejected depends on the step that failed ([FailedStep]), so a
 * decision a control had already taken is kept. Only a run that Temporal reports as FAILED counts. An open
 * run, one that completed and kept the payment on purpose (scheme unreachable), one ended by an operator, and one
 * Temporal no longer knows are left alone; `DomesticPaymentStrandedBeforeClearing` names those payments.
 */
@ApplicationScoped
class AbandonedSubmissionScheduler(
    private val payments: DomesticPaymentRepository,
    private val rail: DomesticPaymentActivitiesImpl,
    private val workflowClient: WorkflowClient,
    private val metrics: PaymentEndMetricsPort,
    private val domainMetrics: DomainMetrics,
    private val clock: Clock,
    @ConfigProperty(name = "openbank.temporal.task-queue", defaultValue = "openbank-domestic-payments")
    private val railQueue: String,
    @ConfigProperty(name = "openbank.domestic.scheme-submission.enabled", defaultValue = "false")
    private val submissionEnabled: Boolean,
) {
    private val log = Logger.getLogger(AbandonedSubmissionScheduler::class.java)
    private var liveness: WorkflowLivenessRecorder? = null

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") ev: StartupEvent) {
        if (submissionEnabled) {
            liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofMinutes(INTERVAL_MINUTES))
        }
    }

    @Scheduled(
        every = "{openbank.domestic.abandoned-submission.interval:5m}",
        delayed = "{openbank.domestic.abandoned-submission.initial-delay:3m}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        if (!submissionEnabled) return
        val runs = DomesticPaymentRuns(workflowClient, railQueue)
        val now = Instant.now(clock)
        for (paymentId in payments.findUnsentValidated(now.minus(Duration.ofMinutes(MIN_AGE_MINUTES)), BATCH_LIMIT)) {
            endIfAbandoned(paymentId, runs, now)
        }
        // The pass is done, also when single payments could not be settled: those have their own counter and alert.
        liveness?.recordSuccess()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun endIfAbandoned(paymentId: UUID, runs: DomesticPaymentRuns, now: Instant) {
        try {
            // First, so that payments that stay VALIDATED for long do not keep the others from their turn.
            payments.markRunChecked(paymentId, now)
            // A blocking call: never on the event loop.
            val step = withContext(Dispatchers.IO) { runs.failedStep(paymentId) }
            if (step != null && rail.rejectNeverSent(paymentId, step)) {
                metrics.recordAbandonedRejected(step)
                log.warnf(
                    "[abandoned-submission] payment %s was never sent and its run failed; rejected (%s)",
                    paymentId,
                    step,
                )
            }
        } catch (ex: Exception) {
            // One payment must not stop the others. The next pass tries it again.
            metrics.recordAbandonedCheckFailed()
            log.warnf(ex, "[abandoned-submission] could not settle the state of payment %s", paymentId)
        }
    }

    private companion object {
        const val WORKFLOW_NAME = "domestic-payment-abandoned-submission"
        const val INTERVAL_MINUTES = 5L

        /** Longer than `submitScheme` may take. */
        const val MIN_AGE_MINUTES = 12L
        const val BATCH_LIMIT = 100
    }
}
