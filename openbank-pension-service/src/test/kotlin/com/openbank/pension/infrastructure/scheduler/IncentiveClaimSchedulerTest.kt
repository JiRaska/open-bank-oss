// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.pension.application.port.out.ContractFundingDirectory
import com.openbank.pension.application.usecase.ClaimRunResult
import com.openbank.pension.application.usecase.ContributionService
import com.openbank.pension.application.usecase.IncentiveService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Clock

class IncentiveClaimSchedulerTest {
    private val incentives = mockk<IncentiveService>()
    private val contributions = mockk<ContributionService>()
    private val directory = mockk<ContractFundingDirectory>()
    private val metrics = mockk<DomainMetrics>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)

    private val scheduler = IncentiveClaimScheduler(incentives, contributions, directory, metrics, Clock.systemUTC())

    init {
        coEvery { directory.fundable() } returns emptyList()
        every { metrics.registerWorkflowLiveness(any(), any()) } returns recorder
        scheduler.registerLiveness(StartupEvent())
    }

    @Test
    fun `monthly claims record filed batches and unavailable formats separately`(): Unit = runBlocking {
        coEvery { incentives.runMonthlyClaims(any(), any()) } returns
            ClaimRunResult(4, listOf(mockk()), setOf("missing"))

        scheduler.monthlyClaims()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("unfiled_format" to 1))
        }
    }

    @Test
    fun `monthly claims awaiting the filing window count no completed batches`(): Unit = runBlocking {
        coEvery { incentives.runMonthlyClaims(any(), any()) } returns ClaimRunResult(4, emptyList(), emptySet())

        scheduler.monthlyClaims()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 0, failedByReason = mapOf("unfiled_format" to 0))
        }
    }

    @Test
    fun `monthly claims report run-level failure when filing aborts`(): Unit = runBlocking {
        coEvery { incentives.runMonthlyClaims(any(), any()) } throws IllegalStateException("filing")

        scheduler.monthlyClaims()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 0, failedByReason = mapOf("filing_aborted" to 1))
        }
    }

    @Test
    fun `monthly claims retain earlier batches when later filing aborts`(): Unit = runBlocking {
        coEvery { incentives.runMonthlyClaims(any(), any()) } answers {
            secondArg<() -> Unit>()()
            error("filing")
        }

        scheduler.monthlyClaims()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("filing_aborted" to 1))
        }
    }

    @Test
    fun `subscription sweep records placed and retryable failures separately`(): Unit = runBlocking {
        coEvery { contributions.sweepMissingSubscriptions(any(), any()) } answers {
            secondArg<(Boolean) -> Unit>()(true)
            secondArg<(Boolean) -> Unit>()(false)
        }

        scheduler.subscriptionSweep()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("subscription" to 1, "discovery" to 0))
        }
    }

    @Test
    fun `subscription sweep retains placed count when discovery fails`(): Unit = runBlocking {
        coEvery { contributions.sweepMissingSubscriptions(any(), any()) } answers {
            secondArg<(Boolean) -> Unit>()(true)
            error("discovery")
        }

        scheduler.subscriptionSweep()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("subscription" to 0, "discovery" to 1))
        }
    }
}
