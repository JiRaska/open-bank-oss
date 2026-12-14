// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.infrastructure.persistence.repository.BranchBookReconciliations
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.lock.ClusterLock
import com.openbank.libs.testing.lock.NoOpClusterLock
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
import java.time.Duration
import java.util.UUID

class BranchBookReconciliationSchedulerTest {
    private val clock = Clock.systemUTC()
    private val reports = mockk<BranchBookReconciliations>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()
    private val interval = Duration.ofMinutes(1)
    private val scheduler = BranchBookReconciliationScheduler(
        reports,
        clock,
        NoOpClusterLock(),
        enabled = true,
        metrics = metrics,
        interval = interval,
    )
    private val bank = UUID.randomUUID()

    @BeforeEach
    fun registerLiveness() {
        every { metrics.registerWorkflowLiveness("branch-book-reconciliation", interval) } returns liveness
        scheduler.onStart(StartupEvent())
    }

    @Test
    fun `records no work for an empty bank list`(): Unit = runBlocking {
        coEvery { reports.banks() } returns emptyList()

        scheduler.reconcile()

        verify(exactly = 1) { liveness.recordRun(succeeded = 0, failedByReason = emptyMap()) }
    }

    @Test
    fun `counts completed reports`(): Unit = runBlocking {
        coEvery { reports.banks() } returns listOf(bank)
        coEvery { reports.run(bank, any()) } returns mockk()

        scheduler.reconcile()

        verify(exactly = 1) { liveness.recordRun(succeeded = 1, failedByReason = emptyMap()) }
    }

    @Test
    fun `counts completed reports and the failure when a later report aborts the run`(): Unit = runBlocking {
        val failedBank = UUID.randomUUID()
        val unattemptedBank = UUID.randomUUID()
        val failure = IllegalStateException("report persistence failed")
        coEvery { reports.banks() } returns listOf(bank, failedBank, unattemptedBank)
        coEvery { reports.run(bank, any()) } returns mockk()
        coEvery { reports.run(failedBank, any()) } throws failure

        assertThat(runCatching { scheduler.reconcile() }.exceptionOrNull()).isSameAs(failure)

        coVerify(exactly = 0) { reports.run(unattemptedBank, any()) }
        verify(exactly = 1) { liveness.recordRun(succeeded = 1, failedByReason = mapOf("report_failed" to 1)) }
    }

    @Test
    fun `records a run failure when bank discovery fails`(): Unit = runBlocking {
        val failure = IllegalStateException("bank discovery failed")
        coEvery { reports.banks() } throws failure

        assertThat(runCatching { scheduler.reconcile() }.exceptionOrNull()).isSameAs(failure)

        verify(exactly = 1) { liveness.recordRun(succeeded = 0, failedByReason = mapOf("report_failed" to 1)) }
    }

    @Test
    fun `counts completed reports without recording success if the lock transaction fails`(): Unit = runBlocking {
        val failure = IllegalStateException("lock transaction commit failed")
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                block()
                verify { liveness wasNot Called }
                throw failure
            }
        }
        val scheduler = BranchBookReconciliationScheduler(reports, clock, lock, true, metrics, interval)
        scheduler.onStart(StartupEvent())
        coEvery { reports.banks() } returns listOf(bank)
        coEvery { reports.run(bank, any()) } returns mockk()

        assertThat(runCatching { scheduler.reconcile() }.exceptionOrNull()).isSameAs(failure)

        verify(exactly = 1) { liveness.recordRun(succeeded = 1, failedByReason = mapOf("lock_failed" to 1)) }
        verify(exactly = 0) { liveness.recordRun(succeeded = 1, failedByReason = emptyMap()) }
    }

    @Test
    fun `propagates cancellation without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { reports.banks() } returns listOf(bank)
        coEvery { reports.run(bank, any()) } throws cancelled

        assertThat(runCatching { scheduler.reconcile() }.exceptionOrNull()).isSameAs(cancelled)

        verify(exactly = 0) { liveness.recordRun(outcome = any()) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }
}
