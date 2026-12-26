// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.schedule

import com.openbank.ledger.application.port.`in`.FxRevaluationUseCase
import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.infrastructure.partition.HibernatePartitionExecutor
import com.openbank.ledger.infrastructure.partition.JournalPartitionMaintainer
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.lock.ClusterLock
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock

/** Failure and success-recording contract of the jobs that run under [ClusterLock]. */
class ClusterLockedJobsTest {

    /** Stands in for the lock's transaction: an escaping failure rolls back, [commitFails] fails the commit. */
    private class TransactionStub(private val acquired: Boolean = true, private val commitFails: Boolean = false) :
        ClusterLock {
        var rolledBack = false

        override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
            if (!acquired) return null
            val result = try {
                block()
            } catch (ex: IllegalStateException) {
                rolledBack = true
                throw ex
            }
            check(!commitFails) { "commit failed" }
            return result
        }
    }

    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns liveness }
    private val clock = Clock.systemUTC()

    private fun jobs(fails: Boolean = false): Map<String, suspend (ClusterLock) -> Unit> {
        val fx = mockk<FxRevaluationUseCase>()
        val runs = mockk<TieOutRunRepository>()
        val partitions = mockk<HibernatePartitionExecutor>(relaxed = true)
        if (fails) {
            coEvery { fx.revalue(any()) } throws IllegalStateException("job failed")
            coEvery { runs.findLatest() } throws IllegalStateException("job failed")
            coEvery { partitions.listChildPartitions(any()) } throws IllegalStateException("job failed")
        } else {
            coEvery { fx.revalue(any()) } returns mockk(relaxed = true)
            coEvery { runs.findLatest() } returns null
        }
        return mapOf(
            "fx revaluation" to { lock ->
                FxRevaluationScheduler(fx, lock, metrics).apply { onStart(StartupEvent()) }.revalueDaily()
            },
            "tie-out freshness" to { lock ->
                TieOutFreshnessWatchdog(runs, clock, lock, metrics)
                    .apply { onStart(StartupEvent()) }.checkFreshness()
            },
            "journal partitions" to { lock ->
                JournalPartitionMaintainer(clock, partitions, 2, 10, false, true, lock, metrics).apply {
                    historySnapshots = mockk(relaxed = true)
                    onStart(StartupEvent())
                }.maintain()
            },
        )
    }

    @Test
    fun `a failure escapes the lock block, so its transaction rolls back`(): Unit = runBlocking {
        jobs(fails = true).forEach { (name, job) ->
            val lock = TransactionStub()
            job(lock)
            assertThat(lock.rolledBack).describedAs(name).isTrue()
        }
        verify(exactly = 0) { liveness.recordSuccess() }
    }

    @Test
    fun `a failed commit is contained and records no success`(): Unit = runBlocking {
        jobs().forEach { (_, job) -> job(TransactionStub(commitFails = true)) }
        verify(exactly = 0) { liveness.recordSuccess() }
    }

    @Test
    fun `cancellation is rethrown and records no success`(): Unit = runBlocking {
        jobs().forEach { (name, job) ->
            val cancelled = object : ClusterLock {
                override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? =
                    throw CancellationException("cancelled")
            }
            assertThat(runCatching { job(cancelled) }.exceptionOrNull())
                .describedAs(name)
                .isInstanceOf(CancellationException::class.java)
        }
        verify(exactly = 0) { liveness.recordSuccess() }
    }

    @Test
    fun `a lost lock records no success`(): Unit = runBlocking {
        jobs().forEach { (_, job) -> job(TransactionStub(acquired = false)) }
        verify(exactly = 0) { liveness.recordSuccess() }
    }

    @Test
    fun `a committed run records success`(): Unit = runBlocking {
        val jobs = jobs()
        jobs.forEach { (_, job) -> job(TransactionStub()) }
        verify(exactly = jobs.size) { liveness.recordSuccess() }
    }
}
