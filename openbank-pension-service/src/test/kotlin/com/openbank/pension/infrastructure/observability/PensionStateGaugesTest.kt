// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The state gauges are COLD-POD SAFE BY ABSENCE: no series before the first snapshot, measured
 * values after, vanished label sets removed, and the refresh liveness recorded only on success.
 */
class PensionStateGaugesTest {

    private val registry = SimpleMeterRegistry()

    private fun domainMetrics(): DomainMetrics {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        return DomainMetrics().apply { registryInstance = instance }
    }

    private fun snapshot(openUnmatched: Long, age: Double, activeContracts: Long = 3) = PensionStateSnapshot(
        contracts = listOf(
            StateRow(mapOf("status" to "ACTIVE", "product_line" to "DPS", "jurisdiction" to "CZ"), activeContracts),
        ),
        aggregates = listOf(StateRow(mapOf("aggregate" to "annuity_provider", "status" to "PENDING_ACTIVATION"), 1)),
        queueOldestAgeSeconds = mapOf("unmatched_payments" to age),
        queueSize = mapOf("unmatched_payments" to openUnmatched),
    )

    private fun gauge(name: String, vararg tags: String) = registry.find(name).tags(*tags).gauge()?.value()

    @Test
    fun `nothing is published before the first snapshot, measured values after it`(): Unit = runBlocking {
        val refresher = PensionStateGaugeRefresher({ snapshot(2, 7200.0) }, domainMetrics(), registry)
        refresher.register(mockk(relaxed = true))

        // A cold pod: the registry knows the gauge names but holds NO series to alert on.
        assertThat(registry.find("openbank.pension.queue.oldest_age_seconds").gauges()).isEmpty()
        assertThat(registry.find("openbank.pension.contracts").gauges()).isEmpty()

        refresher.refresh()

        assertThat(gauge("openbank.pension.queue.size", "queue", "unmatched_payments")).isEqualTo(2.0)
        assertThat(gauge("openbank.pension.queue.oldest_age_seconds", "queue", "unmatched_payments"))
            .isEqualTo(7200.0)
        assertThat(
            gauge("openbank.pension.contracts", "status", "ACTIVE", "product_line", "DPS", "jurisdiction", "CZ"),
        ).isEqualTo(3.0)
        assertThat(
            gauge("openbank.pension.aggregates", "aggregate", "annuity_provider", "status", "PENDING_ACTIVATION"),
        )
            .isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED).tag("workflow", PensionStateGaugeRefresher.WORKFLOW)
                .gauge()?.value(),
        ).isEqualTo(1.0)
        assertOutcome("succeeded")
        val published = registry.find(WorkflowLivenessMetrics.UNITS)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, PensionStateGaugeRefresher.WORKFLOW)
            .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "succeeded").counter()?.count()
        assertThat(published).isEqualTo(4.0)
    }

    @Test
    fun `a label set that disappears is removed, not frozen at its last value`() {
        val publisher = PensionStateGaugePublisher(registry)
        publisher.publish(snapshot(2, 60.0))
        publisher.publish(snapshot(0, 0.0).copy(contracts = emptyList()))

        assertThat(registry.find("openbank.pension.contracts").gauges()).isEmpty()
        assertThat(gauge("openbank.pension.queue.size", "queue", "unmatched_payments")).isEqualTo(0.0)
    }

    @Test
    fun `a failing first snapshot publishes no values or liveness success`(): Unit = runBlocking {
        val refresher = PensionStateGaugeRefresher(
            { error("database unavailable") },
            domainMetrics(),
            registry,
        )
        refresher.register(mockk(relaxed = true))
        refresher.refresh()

        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED).tag("workflow", PensionStateGaugeRefresher.WORKFLOW)
                .gauge()?.value(),
        ).isEqualTo(0.0)
        assertThat(registry.find("openbank.pension.queue.size").gauges()).isEmpty()
        assertOutcome("failed")
    }

    @Test
    fun `a publication failure after the first group records a degraded refresh`(): Unit = runBlocking {
        registry.config().meterFilter(object : MeterFilter {
            override fun map(id: Meter.Id): Meter.Id {
                check(id.name != "openbank.pension.aggregates") { "cannot publish the aggregates" }
                return id
            }
        })
        val refresher = PensionStateGaugeRefresher({ snapshot(2, 60.0) }, domainMetrics(), registry)
        refresher.register(mockk(relaxed = true))

        refresher.refresh()

        assertThat(registry.find("openbank.pension.contracts").gauges()).hasSize(1)
        assertThat(registry.find("openbank.pension.queue.size").gauges()).isEmpty()
        assertOutcome("degraded")
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("refresh cancelled")
        val refresher = PensionStateGaugeRefresher({ throw cancelled }, domainMetrics(), registry)
        refresher.register(mockk(relaxed = true))

        assertThat(runCatching { refresher.refresh() }.exceptionOrNull()).isSameAs(cancelled)
        assertThat(outcomes()).isEmpty()
    }

    private fun assertOutcome(expected: String) {
        val outcome = outcomes().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo(expected)
        assertThat(outcome.count()).isEqualTo(1.0)
    }

    private fun outcomes() = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, PensionStateGaugeRefresher.WORKFLOW).counters()
}
