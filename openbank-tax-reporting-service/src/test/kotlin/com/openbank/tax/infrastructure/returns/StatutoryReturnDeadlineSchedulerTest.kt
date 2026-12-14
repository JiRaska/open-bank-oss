// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.infrastructure.returns

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.tax.application.port.out.StatutoryReturnMetricsPort
import com.openbank.tax.application.usecase.ReportingEntities
import com.openbank.tax.application.usecase.StatutoryReturnService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

class StatutoryReturnDeadlineSchedulerTest {
    private val service = mockk<StatutoryReturnService> { every { catalogues() } returns emptyList() }
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val domainMetrics = mockk<DomainMetrics> {
        every { registerWorkflowLiveness(any(), any()) } returns recorder
    }
    private val metrics = mockk<StatutoryReturnMetricsPort>(relaxed = true)
    private val registry = SimpleMeterRegistry()

    @Test
    fun `a completed check with no breaches publishes one observation`(): Unit = runBlocking {
        coEvery { service.breaches() } returns emptyList()

        scheduler().refresh()

        verify(exactly = 1) { metrics.recordBreaches(0) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 1) }
    }

    @Test
    fun `an unconfigured check does not evaluate deadlines or record an outcome`(): Unit = runBlocking {
        scheduler(start = null).refresh()

        coVerify(exactly = 0) { service.breaches() }
        verify { metrics wasNot Called }
        verify { recorder wasNot Called }
        assertThat(registry.get("openbank_workflow_unconfigured").gauge().value()).isEqualTo(1.0)
    }

    @Test
    fun `a failed read records failure and propagates before publishing a breach count`(): Unit = runBlocking {
        val failure = IllegalStateException("read failed")
        coEvery { service.breaches() } throws failure
        val scheduler = scheduler()

        assertThat(runCatching { scheduler.refresh() }.exceptionOrNull()).isSameAs(failure)

        verify { metrics wasNot Called }
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("check cancelled")
        coEvery { service.breaches() } throws cancelled
        val scheduler = scheduler()

        assertThat(runCatching { scheduler.refresh() }.exceptionOrNull()).isSameAs(cancelled)

        verify { metrics wasNot Called }
        verify { recorder wasNot Called }
    }

    private fun scheduler(start: LocalDate? = LocalDate.of(2026, 1, 1)) = StatutoryReturnDeadlineScheduler(
        service,
        metrics,
        domainMetrics,
        registry,
        ReportingEntities("company", emptyList(), start),
    ).also { it.registerLiveness() }
}
