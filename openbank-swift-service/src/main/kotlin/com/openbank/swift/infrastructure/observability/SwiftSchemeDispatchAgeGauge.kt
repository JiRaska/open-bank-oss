// SPDX-License-Identifier: Apache-2.0

package com.openbank.swift.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.swift.application.port.out.SwiftSchemeDispatchQuery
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
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Age of the oldest MT103 that is VALIDATED with an open scheme claim (#15724). It may have been sent and
 * nothing moves it on its own. NaN until the first query, 0 when there is no such message.
 */
@Startup
@ApplicationScoped
class SwiftSchemeDispatchAgeGauge(
    private val query: SwiftSchemeDispatchQuery,
    private val registry: MeterRegistry?,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
) {
    @Inject
    constructor(
        query: SwiftSchemeDispatchQuery,
        registries: Instance<MeterRegistry>,
        clock: Clock,
        domainMetrics: DomainMetrics,
    ) : this(query, if (registries.isResolvable) registries.get() else null, clock, domainMetrics)

    @Volatile
    private var queried = false

    @Volatile
    private var oldestHeldAt: Instant? = null
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        val r = registry ?: return
        Gauge.builder(AGE_METRIC, this) { it.ageSeconds() }
            .tag("rail", "SWIFT").tag("state", "held").strongReference(true).register(r)
    }

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness =
            domainMetrics.registerWorkflowLiveness("swift-scheme-dispatch-age", Duration.ofSeconds(REFRESH_SECONDS))
    }

    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        oldestHeldAt = query.oldestHeldAt()
        queried = true
        liveness?.recordSuccess()
    }

    private fun ageSeconds(): Double {
        if (!queried) return Double.NaN
        val since = oldestHeldAt ?: return 0.0
        return maxOf(0L, Duration.between(since, Instant.now(clock)).seconds).toDouble()
    }

    companion object {
        const val AGE_METRIC = "openbank.payment.scheme.dispatch.oldest.age.seconds"
        private const val REFRESH_SECONDS = 30L
    }
}
