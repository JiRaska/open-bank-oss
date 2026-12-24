// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.swift.application.port.out.DebtorStandingOutcome
import com.openbank.swift.application.port.out.SwiftDebtorStandingMetrics
import com.openbank.swift.application.usecase.SwiftDebtorStandingRetryService
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration

/**
 * Sweeps the MT103s waiting for a debtor standing answer (#15724). It sees only messages the check
 * itself put on the schedule, never any other VALIDATED message, and does nothing while scheme
 * submission is switched off. A failing database ends the tick without a heartbeat, so
 * `WorkflowLivenessStale` (`swift-debtor-standing-retry`) reports a stopped sweep.
 */
@ApplicationScoped
class SwiftDebtorStandingRetryScheduler(
    private val service: SwiftDebtorStandingRetryService,
    private val metrics: SwiftDebtorStandingMetrics,
    private val domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.enabled", defaultValue = "true")
    private val retryEnabled: Boolean,
    @ConfigProperty(name = "openbank.swift.scheme-submission.enabled", defaultValue = "false")
    private val schemeSubmissionEnabled: Boolean,
    @ConfigProperty(name = "openbank.swift.debtor-standing-retry.batch-size", defaultValue = "20")
    private val batchSize: Int,
) {
    private var liveness: WorkflowLivenessRecorder? = null
    private val log = Logger.getLogger(SwiftDebtorStandingRetryScheduler::class.java)
    private val enabled get() = retryEnabled && schemeSubmissionEnabled

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (enabled) {
            liveness = domainMetrics.registerWorkflowLiveness(
                "swift-debtor-standing-retry",
                Duration.ofSeconds(INTERVAL_SECONDS),
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    @Scheduled(
        every = "\${openbank.swift.debtor-standing-retry.every:30s}",
        delayed = "\${openbank.swift.debtor-standing-retry.delayed:30s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        if (!enabled) return
        service.due(batchSize).forEach { id ->
            try {
                service.retry(id)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // observed-by: openbank_swift_debtor_standing_total{outcome="retry-error"}. The lease
                // lapses and a later tick checks this message again; the rest of the batch goes on.
                metrics.record(DebtorStandingOutcome.RETRY_ERROR)
                log.errorf(ex, "Debtor standing retry of SWIFT message %s failed; continuing the sweep", id)
            }
        }
        liveness?.recordSuccess()
    }

    private companion object {
        const val INTERVAL_SECONDS = 30L
    }
}
