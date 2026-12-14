// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.scheduler

import com.openbank.cardprocessing.application.port.`in`.CardProcessingUseCase
import com.openbank.cardprocessing.application.port.`in`.HoldExpiryRun
import com.openbank.cardprocessing.infrastructure.scheduler.HoldExpirySweep
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class HoldExpirySweepTest {
    private val registry = SimpleMeterRegistry()
    private val useCase = mockk<CardProcessingUseCase>()
    private val domainMetrics = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also {
            every { it.isResolvable } returns true
            every { it.get() } returns registry
        }
    }

    @Test
    fun `a completed release with deferred and failed work records one degraded run`(): Unit = runBlocking {
        coEvery { useCase.releaseExpiredHoldsWithOutcome(10) } returns
            HoldExpiryRun(released = 1, deferred = 1, failure = IllegalStateException("store down"))

        sweep().sweep()

        assertOutcome("degraded")
        val success = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW).gauge()?.value()
        assertThat(success).isEqualTo(0.0)
    }

    @Test
    fun `a sweep with nothing to release records nothing to do`(): Unit = runBlocking {
        coEvery { useCase.releaseExpiredHoldsWithOutcome(10) } returns HoldExpiryRun()

        sweep().sweep()

        assertOutcome("nothing_to_do")
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("sweep cancelled")
        coEvery { useCase.releaseExpiredHoldsWithOutcome(10) } throws cancelled
        val scheduler = sweep()

        assertThat(runCatching { scheduler.sweep() }.exceptionOrNull()).isSameAs(cancelled)
        assertThat(outcomes()).isEmpty()
    }

    private fun sweep() = HoldExpirySweep(useCase, domainMetrics, batchSize = 10).apply {
        registerLiveness(StartupEvent())
    }

    private fun assertOutcome(expected: String) {
        val outcome = outcomes().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo(expected)
        assertThat(outcome.count()).isEqualTo(1.0)
    }

    private fun outcomes() = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW).counters()

    private companion object {
        const val WORKFLOW = "card-processing-hold-expiry"
    }
}
