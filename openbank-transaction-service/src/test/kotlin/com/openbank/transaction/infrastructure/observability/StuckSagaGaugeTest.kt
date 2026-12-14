// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.observability

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.transaction.application.port.out.TransactionRepository
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class StuckSagaGaugeTest {
    private val now = Instant.parse("2026-07-18T10:00:00Z")
    private val stuckAfter = Duration.ofMinutes(5)
    private val repository = mockk<TransactionRepository>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>(relaxUnitFun = true)
    private val gauge = StuckSagaGauge().also {
        it.repository = repository
        it.metrics = metrics
        it.clock = Clock.fixed(now, ZoneOffset.UTC)
        it.stuckAfter = stuckAfter
    }

    @BeforeEach
    fun register() {
        every { metrics.registerWorkflowLiveness("stuck-saga-gauge-refresh", Duration.ofSeconds(30)) } returns recorder
        gauge.register()
    }

    @Test
    fun `a zero count still publishes a fresh observation`(): Unit = runBlocking {
        coEvery { repository.countStuckSagas(now.minus(stuckAfter)) } returns 0L

        gauge.refresh()

        assertThat(gauge.current).isZero()
        verify(exactly = 1) { recorder.recordRun(succeeded = 1) }
    }

    @Test
    fun `query failure retains the previous observation and propagates`(): Unit = runBlocking {
        val failure = IllegalStateException("query failed")
        coEvery { repository.countStuckSagas(any()) } returns 4L andThenThrows failure

        gauge.refresh()
        assertThat(runCatching { gauge.refresh() }.exceptionOrNull()).isSameAs(failure)

        assertThat(gauge.current).isEqualTo(4L)
        verify(exactly = 1) { recorder.recordRun(succeeded = 1) }
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { repository.countStuckSagas(any()) } throws cancelled

        assertThat(runCatching { gauge.refresh() }.exceptionOrNull()).isSameAs(cancelled)

        verify { recorder wasNot Called }
    }
}
