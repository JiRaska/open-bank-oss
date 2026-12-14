// SPDX-License-Identifier: Apache-2.0

package com.openbank.swift.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.swift.application.usecase.SwiftSettlementRedriveService
import com.openbank.swift.application.usecase.SwiftSettlementRedriveService.Result
import com.openbank.swift.infrastructure.observability.SwiftSettlementMetrics
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.util.UUID

/**
 * #13686: sweeps accepted MT103s whose settlement booking is unproven and re-drives each one.
 *
 * A `suspend` @Scheduled method, so Quarkus supplies the Vert.x context the reactive repositories need;
 * there is no blocking bridge. Candidate discovery failure aborts the tick. Message failures are isolated
 * and recorded separately from confirmed bookings. A per-message settlement failure is counted durably by the service
 * (attempts + backoff), and an exhausted message increments `openbank_payment_unsettled_total
 * {outcome="redrive-exhausted"}` while its open clock keeps `SwiftBookingUnsettled` firing.
 */
@ApplicationScoped
class SwiftSettlementRedriveScheduler(
    private val service: SwiftSettlementRedriveService,
    private val metrics: SwiftSettlementMetrics,
    private val domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.swift.settlement-redrive.enabled", defaultValue = "true")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.swift.settlement-redrive.batch-size", defaultValue = "20")
    private val batchSize: Int,
) {
    private var liveness: WorkflowLivenessRecorder? = null
    private val log = Logger.getLogger(SwiftSettlementRedriveScheduler::class.java)

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (enabled) {
            liveness = domainMetrics.registerWorkflowLiveness(
                "swift-settlement-redrive",
                Duration.ofSeconds(INTERVAL_SECONDS),
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    @Scheduled(
        every = "\${openbank.swift.settlement-redrive.every:60s}",
        delayed = "\${openbank.swift.settlement-redrive.delayed:30s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    suspend fun sweep() {
        if (!enabled) return
        val candidates = try {
            service.due(batchSize)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        var settled = 0
        val failures = mutableMapOf<String, Int>()
        for (id in candidates) {
            val reason = when (attempt(id)) {
                Result.SETTLED, Result.LATE_COMPLETION -> {
                    settled++
                    null
                }
                Result.RESCHEDULED -> "rescheduled"
                Result.EXHAUSTED -> "exhausted"
                Result.NOT_CLAIMED -> null
                null -> "redrive_error"
            }
            if (reason != null) failures.merge(reason, 1, Int::plus)
        }
        liveness?.recordRun(succeeded = settled, failedByReason = failures)
    }

    @Suppress("TooGenericExceptionCaught") // One message's error is isolated so the claim can lapse and be retried.
    private suspend fun attempt(id: UUID): Result? = try {
        service.redrive(id).also { result ->
            when (result) {
                Result.EXHAUSTED -> metrics.unsettled(SwiftSettlementMetrics.SwiftOutcome.REDRIVE_EXHAUSTED)
                Result.LATE_COMPLETION -> metrics.unsettled(SwiftSettlementMetrics.SwiftOutcome.LATE_COMPLETION)
                else -> Unit
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        metrics.unsettled(SwiftSettlementMetrics.SwiftOutcome.REDRIVE_ERROR)
        log.errorf(failure, "Settlement re-drive of SWIFT message %s failed; continuing the sweep", id)
        null
    }

    private companion object {
        const val INTERVAL_SECONDS = 60L
    }
}
