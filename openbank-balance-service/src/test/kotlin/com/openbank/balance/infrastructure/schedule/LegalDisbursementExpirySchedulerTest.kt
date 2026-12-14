// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.schedule

import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementKind
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.persistence.lock.ClusterLock
import com.openbank.libs.testing.lock.NoOpClusterLock
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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
import java.util.UUID

class LegalDisbursementExpirySchedulerTest {
    private val service = mockk<LegalFundsService>()
    private val registry = SimpleMeterRegistry()
    private val metrics = mockk<DomainMetrics>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)

    private fun scheduler(lock: ClusterLock = NoOpClusterLock()) =
        LegalDisbursementExpiryScheduler(service, lock).apply {
            domainMetrics = metrics
            registry = this@LegalDisbursementExpirySchedulerTest.registry
            registerLiveness(StartupEvent())
        }

    @BeforeEach
    fun stubMetrics() {
        every {
            metrics.registerWorkflowLiveness(LegalDisbursementExpiryScheduler.WORKFLOW_NAME, any())
        } returns recorder
    }

    @Test
    fun `counts settled allowances and newly reported overdue permits only`(): Unit = runBlocking {
        val overdue = overduePermit()
        coEvery { service.settleProvisionalBatch() } returnsMany listOf(
            LegalFundsService.ProvisionalSettlement(remaining = 3, settled = 2),
            LegalFundsService.ProvisionalSettlement(remaining = 3, settled = 0),
        )
        coEvery { service.overdueUnbooked() } returns listOf(overdue)
        val scheduler = scheduler()

        scheduler.expire()
        scheduler.expire()

        verify(exactly = 1) { recorder.recordRun(succeeded = 3) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 0) }
        assertThat(registry.get(LegalDisbursementExpiryScheduler.PROVISIONAL_METRIC).gauge().value()).isEqualTo(3.0)
        assertThat(registry.get(LegalDisbursementExpiryScheduler.OVERDUE_METRIC).gauge().value()).isEqualTo(1.0)
    }

    @Test
    fun `a failed lock commit leaves gauges and overdue deduplication unchanged`(): Unit = runBlocking {
        val failure = IllegalStateException("lock transaction failed")
        var failNext = true
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                val result = block()
                if (failNext) {
                    verify { recorder wasNot Called }
                    failNext = false
                    throw failure
                }
                return result
            }
        }
        coEvery { service.settleProvisionalBatch() } returns
            LegalFundsService.ProvisionalSettlement(remaining = 3, settled = 2)
        coEvery { service.overdueUnbooked() } returns listOf(overduePermit())
        val scheduler = scheduler(lock)

        assertThat(runCatching { scheduler.expire() }.exceptionOrNull()).isSameAs(failure)

        assertThat(registry.get(LegalDisbursementExpiryScheduler.PROVISIONAL_METRIC).gauge().value()).isZero()
        assertThat(registry.get(LegalDisbursementExpiryScheduler.OVERDUE_METRIC).gauge().value()).isZero()
        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
        verify(exactly = 0) { recorder.recordRun(succeeded = any(), failedByReason = any(), policy = any()) }

        scheduler.expire()

        assertThat(registry.get(LegalDisbursementExpiryScheduler.PROVISIONAL_METRIC).gauge().value()).isEqualTo(3.0)
        assertThat(registry.get(LegalDisbursementExpiryScheduler.OVERDUE_METRIC).gauge().value()).isEqualTo(1.0)
        verify(exactly = 1) { recorder.recordRun(succeeded = 3) }
    }

    private fun overduePermit() = mockk<Disbursement>().also { overdue ->
        every { overdue.transactionId } returns UUID.randomUUID()
        every { overdue.accountId } returns UUID.randomUUID()
        every { overdue.kind } returns DisbursementKind.DEBTOR
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { service.settleProvisionalBatch() } throws cancelled

        assertThat(runCatching { scheduler().expire() }.exceptionOrNull()).isSameAs(cancelled)

        verify { recorder wasNot Called }
    }
}
