// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.statecontribution

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.pension.application.usecase.IncentiveService
import com.openbank.pension.application.usecase.StateContributionReturnService
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class StateContributionDeadlineSchedulerTest {

    @Test
    fun `confirmed filings count when a later return report fails`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
                every { instance.isResolvable } returns true
                every { instance.get() } returns registry
            }
        }
        val incentives = mockk<IncentiveService>()
        coEvery { incentives.submitPending(any()) } coAnswers {
            firstArg<() -> Unit>()()
            Pair(emptyList(), emptySet())
        }
        val returns = mockk<StateContributionReturnService>()
        coEvery { returns.fileReturnReport(any(), any()) } coAnswers {
            secondArg<() -> Unit>()()
            throw IllegalStateException("later return filing failed")
        }
        val clock = Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC)
        val scheduler = StateContributionDeadlineScheduler(incentives, returns, metrics, registry, clock)
        scheduler.register(mockk())

        scheduler.daily()

        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "pension-state-contribution-deadlines")
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "degraded")
                .counter()?.count(),
        ).isEqualTo(1.0)
        val workflow = "pension-state-contribution-deadlines"
        assertThat(
            registry.get(WorkflowLivenessMetrics.UNITS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
                .tags("outcome", "succeeded", WorkflowLivenessMetrics.REASON_TAG, "none")
                .counter().count(),
        ).isEqualTo(2.0)
        assertThat(
            registry.get(WorkflowLivenessMetrics.UNITS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
                .tags("outcome", "failed", WorkflowLivenessMetrics.REASON_TAG, "pass_failed")
                .counter().count(),
        ).isEqualTo(1.0)
        coVerify(exactly = 0) { returns.deadlines(any()) }
    }
}
