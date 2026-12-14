// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.sca.application.port.out.ScaOperatorApprovalEvidencePurge
import com.openbank.sca.application.usecase.OperatorApprovalRetention
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

class OperatorApprovalPurgeSchedulerTest {
    private val clock = Clock.fixed(Instant.parse("2026-07-18T10:00:00Z"), ZoneOffset.UTC)
    private val cutoff = OffsetDateTime.now(clock).minusDays(1826)
    private val store = mockk<ScaOperatorApprovalEvidencePurge>()
    private val retention = OperatorApprovalRetention(store, clock, 1826, 2, 3)
    private val registry = SimpleMeterRegistry()
    private val metrics = mockk<DomainMetrics>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)

    private fun scheduler(enabled: Boolean = true) =
        OperatorApprovalPurgeScheduler(retention, metrics, registry, enabled).apply { register(StartupEvent()) }

    @BeforeEach
    fun stubMetrics() {
        every { metrics.registerWorkflowLiveness("sca-operator-approval-purge", any()) } returns recorder
    }

    @Test
    fun `a disabled purge records no work and registers no outcome`(): Unit = runBlocking {
        scheduler(enabled = false).purge()

        coVerify(exactly = 0) { store.purgeTerminalExpiredBefore(any(), any()) }
        verify(exactly = 0) { metrics.registerWorkflowLiveness(any(), any()) }
        verify { recorder wasNot Called }
    }

    @Test
    fun `a purge with no expired approvals records no work`(): Unit = runBlocking {
        coEvery { store.purgeTerminalExpiredBefore(cutoff, 2) } returns 0

        scheduler().purge()

        verify(exactly = 1) { recorder.recordRun(succeeded = 0) }
        assertThat(purgedRows()).isZero()
    }

    @Test
    fun `a later purge failure retains earlier committed deletions without reporting success`(): Unit = runBlocking {
        coEvery { store.purgeTerminalExpiredBefore(cutoff, 2) } returns 2 andThenThrows
            IllegalStateException("delete failed")

        scheduler().purge()

        coVerify(exactly = 2) { store.purgeTerminalExpiredBefore(cutoff, 2) }
        assertThat(purgedRows()).isEqualTo(2.0)
        verify(exactly = 1) { recorder.recordRun(succeeded = 2, failedByReason = mapOf("purge_failed" to 1)) }
        verify(exactly = 0) { recorder.recordRun(succeeded = 2) }
    }

    @Test
    fun `cancellation retains committed deletions without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { store.purgeTerminalExpiredBefore(cutoff, 2) } returns 2 andThenThrows cancelled

        assertThat(runCatching { scheduler().purge() }.exceptionOrNull()).isSameAs(cancelled)

        assertThat(purgedRows()).isEqualTo(2.0)
        verify { recorder wasNot Called }
    }

    private fun purgedRows() = registry.counter("openbank.sca.operator.approval.purged").count()
}
