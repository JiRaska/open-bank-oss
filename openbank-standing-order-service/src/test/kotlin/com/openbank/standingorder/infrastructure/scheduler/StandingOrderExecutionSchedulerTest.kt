// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.standingorder.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.standingorder.application.port.`in`.StandingOrderExecutionResult
import com.openbank.standingorder.application.port.`in`.StandingOrderUseCase
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock

class StandingOrderExecutionSchedulerTest {
    @Test
    fun `a mixed sweep records one degraded run without advancing liveness`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        val useCase = mockk<StandingOrderUseCase>()
        coEvery { useCase.executeOrders(any()) } returns StandingOrderExecutionResult(scheduled = 1, failed = 1)
        val scheduler = StandingOrderExecutionScheduler().apply {
            standingOrderUseCase = useCase
            clock = Clock.systemUTC()
            domainMetrics = DomainMetrics().apply { registryInstance = instance }
            onStart(StartupEvent())
        }

        scheduler.sweep()

        val counter = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "standing-order-execution")
            .counters().single()
        assertThat(counter.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(counter.count()).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "standing-order-execution").gauge()?.value(),
        ).isEqualTo(0.0)
    }
}
