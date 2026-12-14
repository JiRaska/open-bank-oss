// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.partition

import com.openbank.ledger.infrastructure.persistence.repository.JournalHistorySnapshots
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import com.openbank.libs.persistence.partition.PartitionAction
import com.openbank.libs.persistence.partition.PartitionMaintenance
import com.openbank.libs.persistence.partition.PartitionMaintenanceReport
import com.openbank.libs.persistence.partition.PartitionPlanItem
import com.openbank.libs.persistence.partition.PartitionPolicy
import com.openbank.libs.testing.lock.NoOpClusterLock
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class JournalPartitionMaintainerTest {

    private val clock = Clock.fixed(Instant.parse("2026-07-18T22:00:00Z"), ZoneOffset.UTC)
    private val executor = mockk<HibernatePartitionExecutor>()
    private val snapshots = mockk<JournalHistorySnapshots>()
    private val metrics = mockk<DomainMetrics>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)

    private fun scheduler(lock: ClusterLock = NoOpClusterLock()) = JournalPartitionMaintainer(
        clock = clock,
        executor = executor,
        futureYears = 2,
        retentionYears = 10,
        dropEnabled = false,
        dryRun = true,
        clusterLock = lock,
        domainMetrics = metrics,
    ).apply {
        historySnapshots = snapshots
        onStart(StartupEvent())
    }

    @BeforeEach
    fun stubMetrics() {
        every { metrics.registerWorkflowLiveness("ledger-journal-partition-maintenance", any()) } returns recorder
        coEvery { snapshots.purgeUnavailableSources() } returns 0
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(PartitionMaintenance)
    }

    @Test
    fun `runs maintenance for today's date from the injected clock`(): Unit = runBlocking {
        mockkObject(PartitionMaintenance)
        val expected = LocalDate.of(2026, 7, 18)
        coEvery {
            PartitionMaintenance.maintain(expected, any<PartitionPolicy>(), executor)
        } returns PartitionMaintenanceReport(emptyList(), emptyList(), 0)

        scheduler().maintain()

        coVerify(exactly = 1) { PartitionMaintenance.maintain(expected, any<PartitionPolicy>(), executor) }
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.NothingToDo) }
    }

    @Test
    fun `a maintenance failure is swallowed so the scheduler never crashes`(): Unit = runBlocking {
        mockkObject(PartitionMaintenance)
        coEvery {
            PartitionMaintenance.maintain(any(), any<PartitionPolicy>(), executor)
        } throws IllegalStateException("db down")

        scheduler().maintain()

        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
        coVerify(exactly = 0) { snapshots.purgeUnavailableSources() }
    }

    @Test
    fun `counts committed actions and purged snapshots`(): Unit = runBlocking {
        mockkObject(PartitionMaintenance)
        val create = PartitionPlanItem(PartitionAction.CREATE, "journal_entries_2027", "roll forward", "CREATE")
        val audit = PartitionPlanItem(PartitionAction.DETACH, "journal_entries_2016", "retention", "DETACH")
        coEvery { PartitionMaintenance.maintain(any(), any(), executor) } returns
            PartitionMaintenanceReport(listOf(create), listOf(audit), 7)
        coEvery { snapshots.purgeUnavailableSources() } returns 2

        scheduler().maintain()

        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Succeeded(5)) }
    }

    @Test
    fun `a failed lock commit propagates without reporting success`(): Unit = runBlocking {
        mockkObject(PartitionMaintenance)
        val failure = IllegalStateException("lock transaction failed")
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                block()
                verify { recorder wasNot Called }
                throw failure
            }
        }
        coEvery { PartitionMaintenance.maintain(any(), any(), executor) } returns
            PartitionMaintenanceReport(emptyList(), emptyList(), 0)
        coEvery { snapshots.purgeUnavailableSources() } returns 1

        assertThat(runCatching { scheduler(lock).maintain() }.exceptionOrNull()).isSameAs(failure)

        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { recorder.recordRun(WorkflowOutcome.Succeeded(1)) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        mockkObject(PartitionMaintenance)
        val cancelled = CancellationException("run cancelled")
        coEvery { PartitionMaintenance.maintain(any(), any(), executor) } throws cancelled

        assertThat(runCatching { scheduler().maintain() }.exceptionOrNull()).isSameAs(cancelled)

        verify { recorder wasNot Called }
    }
}
