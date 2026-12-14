// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.schedule

import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.domain.model.TieOutRunRecord
import com.openbank.ledger.domain.model.TieOutRunStatus
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import com.openbank.libs.testing.lock.NoOpClusterLock
import io.mockk.Called
import io.mockk.coEvery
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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** Each observed tie-out state is a verdict produced by the watchdog. */
class TieOutFreshnessWatchdogTest {

    private val now = Instant.parse("2026-07-16T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val runs = mockk<TieOutRunRepository>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()
    private val watchdog = TieOutFreshnessWatchdog(runs, clock, NoOpClusterLock(), metrics)

    @BeforeEach
    fun register() {
        every { metrics.registerWorkflowLiveness(TieOutFreshnessWatchdog.WORKFLOW_NAME, any()) } returns liveness
        watchdog.onStart(StartupEvent())
    }

    private fun run(age: Duration, status: TieOutRunStatus) = TieOutRunRecord(
        id = UUID.randomUUID(),
        asOf = LocalDate.of(2026, 7, 15),
        runAt = now.minus(age),
        status = status,
        accountsChecked = 4,
        breaks = 0,
        errors = if (status == TieOutRunStatus.ERROR) 1 else 0,
    )

    @Test
    fun `handles absence of any run`(): Unit = runBlocking {
        coEvery { runs.findLatest() } returns null
        watchdog.checkFreshness() // logs ERROR for the missing run
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `fresh OK run passes quietly`(): Unit = runBlocking {
        coEvery { runs.findLatest() } returns run(Duration.ofHours(4), TieOutRunStatus.OK)
        watchdog.checkFreshness()
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `stale run is escalated without throwing`(): Unit = runBlocking {
        coEvery { runs.findLatest() } returns run(Duration.ofHours(26), TieOutRunStatus.OK)
        watchdog.checkFreshness()
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `fresh ERROR run is escalated without throwing`(): Unit = runBlocking {
        coEvery { runs.findLatest() } returns run(Duration.ofHours(4), TieOutRunStatus.ERROR)
        watchdog.checkFreshness()
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `a failed read records failure and keeps the hourly cadence`(): Unit = runBlocking {
        coEvery { runs.findLatest() } throws IllegalStateException("database unavailable")

        watchdog.checkFreshness()

        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `a failed lock commit propagates without reporting success`(): Unit = runBlocking {
        val failure = IllegalStateException("lock transaction failed")
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                block()
                verify { liveness wasNot Called }
                throw failure
            }
        }
        val watchdog = TieOutFreshnessWatchdog(runs, clock, lock, metrics)
        watchdog.onStart(StartupEvent())
        coEvery { runs.findLatest() } returns null

        assertThat(runCatching { watchdog.checkFreshness() }.exceptionOrNull()).isSameAs(failure)

        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { runs.findLatest() } throws cancelled

        assertThat(runCatching { watchdog.checkFreshness() }.exceptionOrNull()).isSameAs(cancelled)

        verify { liveness wasNot Called }
    }
}
