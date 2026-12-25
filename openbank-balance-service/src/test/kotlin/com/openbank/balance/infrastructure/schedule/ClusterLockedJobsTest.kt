// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.`in`.ReconcileBalancesUseCase
import com.openbank.balance.application.port.out.BalanceRepository
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.application.port.out.ReconciliationRecordRepository
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.infrastructure.persistence.repository.BranchBookReconciliations
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.lock.ClusterLock
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration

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

    /** The jobs whose scheduler method never throws. */
    private fun jobs(fails: Boolean = false): Map<String, suspend (ClusterLock) -> Unit> {
        val reconcile = mockk<ReconcileBalancesUseCase>()
        val records = mockk<ReconciliationRecordRepository>()
        val balances = mockk<BalanceRepository>()
        if (fails) {
            coEvery { reconcile.reconcile(any()) } throws IllegalStateException("job failed")
            coEvery { records.findLatest() } throws IllegalStateException("job failed")
            coEvery { balances.findCreditsMaturingOn(any()) } throws IllegalStateException("job failed")
        } else {
            coEvery { reconcile.reconcile(any()) } returns mockk(relaxed = true)
            coEvery { records.findLatest() } returns null
            coEvery { balances.findCreditsMaturingOn(any()) } returns emptyList()
        }
        return mapOf(
            "reconciliation" to { lock ->
                BalanceReconciliationScheduler(reconcile, clock, lock, metrics)
                    .apply { onStart(StartupEvent()) }.runDaily()
            },
            "freshness" to { lock ->
                ReconciliationFreshnessWatchdog(records, clock, lock, metrics)
                    .apply { onStart(StartupEvent()) }.checkFreshness()
            },
            "value-date roll" to { lock ->
                ValueDateRollScheduler(balances, mockk(), AccountingClock.bank(clock), lock)
                    .apply {
                        domainMetrics = metrics
                        registerLiveness(StartupEvent())
                    }.rollDaily()
            },
        )
    }

    @Test
    fun `rethrowing jobs record success only after the commit`() {
        val holds = mockk<HoldRepository> { coEvery { findExpiredOrdinary(any(), any(), any()) } returns emptyList() }
        val legal = mockk<LegalFundsService> {
            coEvery { settleProvisional() } returns 0
            coEvery { overdueUnbooked() } returns emptyList()
        }
        val books = mockk<BranchBookReconciliations> { coEvery { banks() } returns emptyList() }
        val rethrowing = listOf<suspend (ClusterLock) -> Unit>(
            { lock ->
                OrdinaryHoldExpiryScheduler(holds, mockk(), lock, clock).apply {
                    domainMetrics = metrics
                    registerLiveness(StartupEvent())
                }.expire()
            },
            { lock ->
                LegalDisbursementExpiryScheduler(legal, lock).apply {
                    domainMetrics = metrics
                    registry = SimpleMeterRegistry()
                    registerLiveness(StartupEvent())
                }.expire()
            },
            { lock ->
                BranchBookReconciliationScheduler(books, clock, lock, true, metrics, Duration.ofMinutes(1))
                    .apply { onStart(StartupEvent()) }.reconcile()
            },
        )

        rethrowing.forEach { job ->
            assertThatThrownBy { runBlocking { job(TransactionStub(commitFails = true)) } }
                .hasMessageContaining("commit failed")
            runBlocking { job(TransactionStub(acquired = false)) }
        }
        verify(exactly = 0) { liveness.recordSuccess() }

        rethrowing.forEach { job -> runBlocking { job(TransactionStub()) } }
        verify(exactly = rethrowing.size) { liveness.recordSuccess() }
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
