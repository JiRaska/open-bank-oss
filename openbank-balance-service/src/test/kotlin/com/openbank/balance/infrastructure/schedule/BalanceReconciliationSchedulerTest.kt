// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.`in`.ReconcileBalancesUseCase
import com.openbank.balance.domain.reconciliation.CurrencyReconciliation
import com.openbank.balance.domain.reconciliation.ReconciliationReport
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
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
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The scheduler runs the tie-out using the injected clock and records its outcome. The atomic
 * cross-pod exclusion itself is [ClusterLock]/`PostgresClusterLock`'s own concern, proven once
 * against a real database in `openbank-ledger-service`'s `ClusterLockIT`, not re-proven per
 * caller.
 */
class BalanceReconciliationSchedulerTest {

    private val today = LocalDate.of(2026, 7, 18)
    private val clock = Clock.fixed(Instant.parse("2026-07-18T22:00:00Z"), ZoneOffset.UTC)
    private val reconcile = mockk<ReconcileBalancesUseCase>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()
    private val scheduler = BalanceReconciliationScheduler(reconcile, clock, NoOpClusterLock(), metrics)

    @BeforeEach
    fun registerLiveness() {
        every { metrics.registerWorkflowLiveness("balance-reconciliation", Duration.ofDays(1)) } returns liveness
        scheduler.onStart(StartupEvent())
    }

    private fun report(hasDrift: Boolean) = ReconciliationReport(
        asOf = today,
        generatedAt = OffsetDateTime.now(clock),
        tolerance = BigDecimal.ZERO,
        currencies = listOf(
            CurrencyReconciliation(
                currency = "CZK",
                ledgerControlBalance = BigDecimal.TEN,
                subLedgerBookedSum = if (hasDrift) BigDecimal.ONE else BigDecimal.TEN,
                difference = if (hasDrift) BigDecimal("-9") else BigDecimal.ZERO,
                withinTolerance = !hasDrift,
            ),
        ),
    )

    @Test
    fun `runs the tie-out for today's date from the injected clock`(): Unit = runBlocking {
        coEvery { reconcile.reconcile(today) } returns report(hasDrift = false)
        scheduler.runDaily()
        coVerify(exactly = 1) { reconcile.reconcile(today) }
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `a completed report with drift is recorded`(): Unit = runBlocking {
        coEvery { reconcile.reconcile(today) } returns report(hasDrift = true)

        scheduler.runDaily()

        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `a use-case failure is recorded and swallowed`(): Unit = runBlocking {
        coEvery { reconcile.reconcile(today) } throws IllegalStateException("ledger unreachable")

        scheduler.runDaily()

        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `a lock commit failure propagates without recording success`(): Unit = runBlocking {
        val failure = IllegalStateException("lock transaction commit failed")
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                block()
                verify { liveness wasNot Called }
                throw failure
            }
        }
        val scheduler = BalanceReconciliationScheduler(reconcile, clock, lock, metrics)
        scheduler.onStart(StartupEvent())
        coEvery { reconcile.reconcile(today) } returns report(hasDrift = false)

        assertThat(runCatching { scheduler.runDaily() }.exceptionOrNull()).isSameAs(failure)

        coVerify(exactly = 1) { reconcile.reconcile(today) }
        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { reconcile.reconcile(today) } throws cancelled

        assertThat(runCatching { scheduler.runDaily() }.exceptionOrNull()).isSameAs(cancelled)

        verify { liveness wasNot Called }
    }
}
