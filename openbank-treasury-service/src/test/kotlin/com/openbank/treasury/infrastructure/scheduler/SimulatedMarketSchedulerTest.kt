// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.treasury.application.port.`in`.SimulatedMarketRun
import com.openbank.treasury.application.port.`in`.TreasuryDealUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SimulatedMarketSchedulerTest {
    private val deals = mockk<TreasuryDealUseCase>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()
    private val scheduler = SimulatedMarketScheduler(deals, metrics, enabled = true)

    init {
        every { metrics.registerWorkflowLiveness(any(), any()) } returns recorder
        scheduler.registerLiveness(StartupEvent())
    }

    @Test
    fun `records completed deal transitions and failures separately`(): Unit = runBlocking {
        coEvery { deals.runSimulatedMarket() } returns SimulatedMarketRun(
            moved = 2,
            failures = listOf(IllegalStateException("settlement")),
            declined = 3,
        )
        scheduler.run()
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 2, failedByReason = mapOf("deal_transition" to 1, "discovery" to 0))
        }
    }

    @Test
    fun `declined quotes have no deal transition to count`(): Unit = runBlocking {
        coEvery { deals.runSimulatedMarket() } returns SimulatedMarketRun(0, emptyList(), declined = 1)
        scheduler.run()
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 0, failedByReason = mapOf("deal_transition" to 0, "discovery" to 0))
        }
    }

    @Test
    fun `retains moves when the pass stops at later discovery`(): Unit = runBlocking {
        coEvery { deals.runSimulatedMarket() } returns SimulatedMarketRun(
            moved = 2,
            failures = emptyList(),
            discoveryFailure = IllegalStateException("maturity discovery"),
        )
        scheduler.run()
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 2, failedByReason = mapOf("deal_transition" to 0, "discovery" to 1))
        }
    }

    @Test
    fun `records a pass that aborts before returning a result`(): Unit = runBlocking {
        coEvery { deals.runSimulatedMarket() } throws IllegalStateException("discovery")
        scheduler.run()
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }
}
