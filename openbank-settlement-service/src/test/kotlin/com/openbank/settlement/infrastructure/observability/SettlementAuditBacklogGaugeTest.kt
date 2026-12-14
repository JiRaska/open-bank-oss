// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.settlement.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.settlement.application.port.out.SettlementOutboxRepository
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SettlementAuditBacklogGaugeTest {
    private val registry = SimpleMeterRegistry()
    private val repository = mockk<SettlementOutboxRepository>()
    private val now = Instant.parse("2026-12-01T10:00:00Z")
    private val metrics = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also {
            every { it.isResolvable } returns true
            every { it.get() } returns registry
        }
    }

    @Test
    fun `a known empty backlog publishes a zero age and a successful observation`(): Unit = runBlocking {
        coEvery { repository.oldestUnsentAt() } returns null

        gauge().refresh()

        assertThat(age()).isZero()
        assertThat(outcomeCount("succeeded")).isEqualTo(1.0)
    }

    @Test
    fun `a query failure retains the last published age and records a failed observation`(): Unit = runBlocking {
        val failure = IllegalStateException("query failed")
        coEvery { repository.oldestUnsentAt() } returns now.minusSeconds(90) andThenThrows failure
        val gauge = gauge()
        gauge.refresh()

        val observed = runCatching { gauge.refresh() }.exceptionOrNull()

        assertThat(observed).isSameAs(failure)
        assertThat(age()).isEqualTo(90.0)
        assertThat(outcomeCount("succeeded")).isEqualTo(1.0)
        assertThat(outcomeCount("failed")).isEqualTo(1.0)
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("refresh cancelled")
        coEvery { repository.oldestUnsentAt() } throws cancelled
        val gauge = gauge()

        val observed = runCatching { gauge.refresh() }.exceptionOrNull()

        assertThat(observed).isSameAs(cancelled)
        assertThat(registry.find(WorkflowLivenessMetrics.OUTCOMES).counters()).isEmpty()
    }

    private fun gauge() = SettlementAuditBacklogGauge(repository, registry, Clock.fixed(now, ZoneOffset.UTC), metrics)

    private fun age() = registry.get(SettlementAuditBacklogGauge.METRIC).tag("service", "settlement").gauge().value()

    private fun outcomeCount(outcome: String) = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "settlement-audit-backlog")
        .tag(WorkflowLivenessMetrics.OUTCOME_TAG, outcome).counter()?.count()
}
