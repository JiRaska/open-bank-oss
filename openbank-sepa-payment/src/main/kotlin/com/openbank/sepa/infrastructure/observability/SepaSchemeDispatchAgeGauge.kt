// SPDX-License-Identifier: Apache-2.0

package com.openbank.sepa.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.sepa.application.port.out.SepaSchemeDispatchSnapshot
import com.openbank.sepa.application.port.out.SepaSchemeDispatchQuery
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Age of the oldest VALIDATED payment per dispatch state (#19423): `held` may have reached the scheme and has
 * no finished answer, `unknown` was validated by a release without the marker, `unsent` provably never left.
 * All three series exist from startup: NaN until the first query, 0 when there is no such payment.
 */
@Startup
@ApplicationScoped
class SepaSchemeDispatchAgeGauge(
    private val query: SepaSchemeDispatchQuery,
    private val registry: MeterRegistry?,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
) {
    @Inject
    constructor(
        query: SepaSchemeDispatchQuery,
        registries: Instance<MeterRegistry>,
        clock: Clock,
        domainMetrics: DomainMetrics,
    ) : this(query, if (registries.isResolvable) registries.get() else null, clock, domainMetrics)

    private val snapshot = AtomicReference<SepaSchemeDispatchSnapshot?>()
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        val r = registry ?: return
        register(r, "held") { it.oldestHeldAt }
        register(r, "unknown") { it.oldestUnknownAt }
        register(r, "unsent") { it.oldestUnsentAt }
    }

    private fun register(r: MeterRegistry, state: String, oldest: (SepaSchemeDispatchSnapshot) -> Instant?) {
        Gauge.builder(AGE_METRIC, this) { it.ageSeconds(oldest) }
            .tag("rail", "SEPA").tag("state", state).strongReference(true).register(r)
    }

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness("sepa-scheme-dispatch-age", Duration.ofSeconds(REFRESH_SECONDS))
    }

    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        snapshot.set(query.snapshot())
        liveness?.recordSuccess()
    }

    private fun ageSeconds(oldest: (SepaSchemeDispatchSnapshot) -> Instant?): Double {
        val known = snapshot.get() ?: return Double.NaN
        val since = oldest(known) ?: return 0.0
        return maxOf(0L, Duration.between(since, Instant.now(clock)).seconds).toDouble()
    }

    companion object {
        const val AGE_METRIC = "openbank.payment.scheme.dispatch.oldest.age.seconds"
        private const val REFRESH_SECONDS = 30L
    }
}
