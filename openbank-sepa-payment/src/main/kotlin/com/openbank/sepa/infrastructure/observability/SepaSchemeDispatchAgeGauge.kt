// SPDX-License-Identifier: Apache-2.0

package com.openbank.sepa.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.sepa.application.port.out.SepaSchemeDispatchQuery
import com.openbank.sepa.application.port.out.SepaSchemeDispatchSnapshot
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
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * Age of the oldest VALIDATED payment and the number of them per dispatch state (#19423): `held` may have
 * reached the scheme and has no finished answer, `unknown` was validated by a release without the marker,
 * `unsent` provably never left. The number of held payments counts only claims older than [OVERDUE], so a
 * payment that is being sent does not move it.
 *
 * Every series exists from startup: NaN until the first query, 0 when there is no such payment. `unsent`
 * is exported only while submission is switched on: while it is off, waiting is what was ordered. The switch
 * itself is exported, so a missing `unsent` series can be told from a deliberate one.
 */
@Startup
@ApplicationScoped
class SepaSchemeDispatchAgeGauge(
    private val query: SepaSchemeDispatchQuery,
    private val registry: MeterRegistry?,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
    private val submissionEnabled: Boolean,
) {
    @Inject
    constructor(
        query: SepaSchemeDispatchQuery,
        registries: Instance<MeterRegistry>,
        clock: Clock,
        domainMetrics: DomainMetrics,
        @ConfigProperty(name = "openbank.sepa.scheme-submission.enabled", defaultValue = "false")
        submissionEnabled: Boolean,
    ) : this(query, if (registries.isResolvable) registries.get() else null, clock, domainMetrics, submissionEnabled)

    private val snapshot = AtomicReference<SepaSchemeDispatchSnapshot?>()
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        val r = registry ?: return
        Gauge.builder(SWITCH_METRIC, this) { if (it.submissionEnabled) 1.0 else 0.0 }
            .tag("rail", "SEPA").strongReference(true).register(r)
        register(r, "held", { it.oldestHeldAt }, { it.overdueHeldCount })
        register(r, "unknown", { it.oldestUnknownAt }, { it.unknownCount })
        if (submissionEnabled) register(r, "unsent", { it.oldestUnsentAt }, { it.unsentCount })
    }

    private fun register(
        r: MeterRegistry,
        state: String,
        oldest: (SepaSchemeDispatchSnapshot) -> Instant?,
        count: (SepaSchemeDispatchSnapshot) -> Long,
    ) {
        Gauge.builder(AGE_METRIC, this) { it.ageSeconds(oldest) }
            .tag("rail", "SEPA").tag("state", state).strongReference(true).register(r)
        Gauge.builder(PAYMENTS_METRIC, this) { it.snapshot.get()?.let(count)?.toDouble() ?: Double.NaN }
            .tag("rail", "SEPA").tag("state", state).strongReference(true).register(r)
    }

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness =
            domainMetrics.registerWorkflowLiveness("sepa-scheme-dispatch-age", Duration.ofSeconds(REFRESH_SECONDS))
    }

    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        snapshot.set(query.snapshot(overdueBefore = Instant.now(clock).minus(OVERDUE)))
        liveness?.recordSuccess()
    }

    private fun ageSeconds(oldest: (SepaSchemeDispatchSnapshot) -> Instant?): Double {
        val known = snapshot.get() ?: return Double.NaN
        val since = oldest(known) ?: return 0.0
        return maxOf(0L, Duration.between(since, Instant.now(clock)).seconds).toDouble()
    }

    companion object {
        const val AGE_METRIC = "openbank.payment.scheme.dispatch.oldest.age.seconds"
        const val PAYMENTS_METRIC = "openbank.payment.scheme.dispatch.payments"
        const val SWITCH_METRIC = "openbank.payment.scheme.submission.enabled"

        /** No attempt runs this long: the workflow gives up within 10 minutes. */
        val OVERDUE: Duration = Duration.ofMinutes(15)
        private const val REFRESH_SECONDS = 30L
    }
}
