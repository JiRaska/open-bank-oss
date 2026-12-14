// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.out.ReconciliationRecordRepository
import com.openbank.balance.domain.reconciliation.CurrencyReconciliation
import com.openbank.balance.domain.reconciliation.ReconciliationReport
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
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
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** A completed check reports one verdict for each observed freshness state. */
class ReconciliationFreshnessWatchdogTest {

    private val now = Instant.parse("2026-07-18T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val records = mockk<ReconciliationRecordRepository>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()
    private val watchdog = ReconciliationFreshnessWatchdog(records, clock, NoOpClusterLock(), metrics)

    @BeforeEach
    fun registerLiveness() {
        every { metrics.registerWorkflowLiveness("balance-reconciliation-freshness", Duration.ofHours(1)) } returns
            liveness
        watchdog.onStart(StartupEvent())
    }

    private fun reportAge(age: Duration) = ReconciliationReport(
        asOf = LocalDate.of(2026, 7, 17),
        generatedAt = OffsetDateTime.ofInstant(now.minus(age), ZoneOffset.UTC),
        tolerance = BigDecimal.ZERO,
        currencies = listOf(
            CurrencyReconciliation(
                currency = "CZK",
                ledgerControlBalance = BigDecimal.TEN,
                subLedgerBookedSum = BigDecimal.TEN,
                difference = BigDecimal.ZERO,
                withinTolerance = true,
            ),
        ),
    )

    @Test
    fun `handles absence of any run`(): Unit = runBlocking {
        coEvery { records.findLatest() } returns null
        watchdog.checkFreshness() // logs ERROR for the missing tie-out
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `fresh run passes quietly`(): Unit = runBlocking {
        coEvery { records.findLatest() } returns reportAge(Duration.ofHours(4))
        watchdog.checkFreshness()
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `stale run is escalated without throwing`(): Unit = runBlocking {
        coEvery { records.findLatest() } returns reportAge(Duration.ofHours(26))
        watchdog.checkFreshness()
        verify(exactly = 1) { liveness.recordRun(succeeded = 1) }
    }

    @Test
    fun `a failed read records failure and keeps the hourly cadence`(): Unit = runBlocking {
        coEvery { records.findLatest() } throws IllegalStateException("database unavailable")

        watchdog.checkFreshness()

        verify(exactly = 1) { liveness.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { liveness.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { records.findLatest() } throws cancelled

        assertThat(runCatching { watchdog.checkFreshness() }.exceptionOrNull()).isSameAs(cancelled)

        verify { liveness wasNot Called }
    }
}
