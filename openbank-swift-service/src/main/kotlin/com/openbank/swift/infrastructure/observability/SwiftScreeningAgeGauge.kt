// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.swift.application.port.out.SwiftScreeningHoldQuery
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
 * Age of the oldest MT103 held by sanctions screening (`state="held"`), of the oldest one that no decision can
 * clear (`state="not-clearable"`) and of the oldest stop whose compliance case is not open
 * (`state="case-pending"`) (#15724). Only recorded stops count, so a VALIDATED
 * message that screening never held is not part of it. NaN until the first query, 0 when there is none.
 */
@Startup
@ApplicationScoped
class SwiftScreeningAgeGauge(
    private val query: SwiftScreeningHoldQuery,
    private val registry: MeterRegistry?,
    private val clock: Clock,
    private val domainMetrics: DomainMetrics,
) {
    @Inject
    constructor(
        query: SwiftScreeningHoldQuery,
        registries: Instance<MeterRegistry>,
        clock: Clock,
        domainMetrics: DomainMetrics,
    ) : this(query, if (registries.isResolvable) registries.get() else null, clock, domainMetrics)

    private data class Reading(val heldSince: Instant?, val notClearableSince: Instant?, val unopenedSince: Instant?)

    @Volatile
    private var reading: Reading? = null
    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun register() {
        val r = registry ?: return
        gauge(r, "held") { it.heldSince }
        gauge(r, "not-clearable") { it.notClearableSince }
        gauge(r, "case-pending") { it.unopenedSince }
    }

    fun onStart(@Observes @Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        liveness = domainMetrics.registerWorkflowLiveness("swift-screening-age", Duration.ofSeconds(REFRESH_SECONDS))
    }

    @Scheduled(every = "30s", delayed = "15s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        reading = Reading(query.oldestHeldSince(), query.oldestNotClearableSince(), query.oldestUnopenedSince())
        liveness?.recordSuccess()
    }

    private fun gauge(registry: MeterRegistry, state: String, since: (Reading) -> Instant?) {
        Gauge.builder(AGE_METRIC, this) { it.ageSeconds(since) }
            .tag("state", state).strongReference(true).register(registry)
    }

    private fun ageSeconds(since: (Reading) -> Instant?): Double {
        val current = reading ?: return Double.NaN
        val start = since(current) ?: return 0.0
        return maxOf(0L, Duration.between(start, Instant.now(clock)).seconds).toDouble()
    }

    companion object {
        const val AGE_METRIC = "openbank.swift.screening.oldest.age.seconds"
        private const val REFRESH_SECONDS = 30L
    }
}
