// SPDX-License-Identifier: Apache-2.0

package com.openbank.sepa.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.sepa.application.port.out.SepaBookingAgeSnapshot
import com.openbank.sepa.application.port.out.SepaBookingQuery
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.runtime.StartupEvent
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** Tracked pending age is a lower bound; unknown coverage is reported separately. */
@Startup
@ApplicationScoped
class SepaBookingAgeGauge(
    private val query: SepaBookingQuery,
    private val registry: MeterRegistry?,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
) {
    @Inject
    constructor(
        query: SepaBookingQuery,
        registries: Instance<MeterRegistry>,
        clock: Clock,
        domainMetrics: DomainMetrics,
    ) : this(query, if (registries.isResolvable) registries.get() else null, clock, domainMetrics)

    private val snapshot = AtomicReference<SepaBookingAgeSnapshot?>()
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        val r = registry ?: return
        Gauge.builder(AGE_METRIC, this) { it.ageSeconds() }
            .tag("rail", "SEPA").strongReference(true).register(r)
        Gauge.builder(UNKNOWN_METRIC, this) { it.snapshot.get()?.unknownLegacyCount?.toDouble() ?: Double.NaN }
            .tag("rail", "SEPA").strongReference(true).register(r)
    }

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness("sepa-booking-age", Duration.ofSeconds(REFRESH_SECONDS))
    }

    @Suppress("TooGenericExceptionCaught") // Record a failed refresh before rethrowing it.
    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        val current = try {
            query.bookingAgeSnapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness?.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        snapshot.set(current)
        // The workflow publishes one observation, including a snapshot of an empty queue.
        liveness?.recordRun(succeeded = 1)
    }

    private fun ageSeconds(): Double {
        val known = snapshot.get() ?: return Double.NaN
        val oldest = known.oldestDueAt ?: return 0.0
        return maxOf(0L, Duration.between(oldest, Instant.now(clock)).seconds).toDouble()
    }

    companion object {
        const val AGE_METRIC = "openbank.payment.booking.tracked.pending.oldest.age.seconds"
        const val UNKNOWN_METRIC = "openbank.payment.booking.unknown.coverage"
        private const val REFRESH_SECONDS = 30L
    }
}
