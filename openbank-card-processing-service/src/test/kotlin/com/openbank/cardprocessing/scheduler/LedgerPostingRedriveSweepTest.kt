// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.scheduler

import com.openbank.cardprocessing.application.port.out.PostingBacklog
import com.openbank.cardprocessing.application.usecase.LedgerPostingRedriver
import com.openbank.cardprocessing.application.usecase.LedgerPostingRedriver.RedriveBatch
import com.openbank.cardprocessing.application.usecase.RedriveResult
import com.openbank.cardprocessing.infrastructure.scheduler.LedgerPostingRedriveSweep
import com.openbank.cardprocessing.support.capturePostingLogs
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * The tick's own control flow: cancellation must propagate (a `runCatching` swallows it), the two
 * halves are independent, and the heartbeat is only recorded when both returned.
 */
class LedgerPostingRedriveSweepTest {

    private val redriver = mockk<LedgerPostingRedriver>()
    private val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns liveness }
    private val meterRegistry = SimpleMeterRegistry()
    private val registry = mockk<Instance<MeterRegistry>> {
        every { isResolvable } returns true
        every { get() } returns meterRegistry
    }
    private val sweep = LedgerPostingRedriveSweep(redriver, metrics, registry).also {
        it.registerLiveness(mockk(relaxed = true))
    }

    @Test
    fun `cancellation propagates out of the tick`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } throws CancellationException("shutdown")
        coEvery { redriver.backlog() } returns PostingBacklog(0, 0)

        assertThatThrownBy { runBlocking { sweep.sweep() } }.isInstanceOf(CancellationException::class.java)

        verify { liveness wasNot Called }
    }

    @Test
    fun `a failing re-drive still refreshes the backlog without logging exception data or recording a heartbeat`() {
        val message = "synthetic-private-redrive-message"
        val cause = "synthetic-private-redrive-cause"
        coEvery { redriver.redriveBatch() } throws IllegalStateException(message, IllegalArgumentException(cause))
        coEvery { redriver.backlog() } returns PostingBacklog(unposted = 3, exhausted = 1)

        val logs = capturePostingLogs { runBlocking { sweep.sweep() } }

        coVerify(exactly = 1) { redriver.backlog() }
        verifyOutcome(0, "redrive" to 1)
        assertThat(meterRegistry.find("openbank.card.processing.ledger.posting.unposted").gauge()!!.value())
            .isEqualTo(3.0)
        assertThat(meterRegistry.find("openbank.card.processing.ledger.posting.exhausted").gauge()!!.value())
            .isEqualTo(1.0)
        assertThat(logs).isNotEmpty()
        assertThat(
            logs.any {
                it.text.contains("ledger posting re-drive failed (failureType=IllegalStateException)")
            },
        ).isTrue()
        assertThat(logs.map { it.text }.joinToString()).doesNotContain(message, cause, "books are missing")
        assertThat(logs.mapNotNull { it.thrown }).isEmpty()
    }

    @Test
    fun `a failing backlog read preserves gauges without logging exception data or recording a heartbeat`() {
        val message = "synthetic-private-backlog-message"
        val cause = "synthetic-private-backlog-cause"
        coEvery { redriver.redriveBatch() } returns RedriveBatch(RedriveResult(posted = 2))
        coEvery { redriver.backlog() } returns PostingBacklog(unposted = 4, exhausted = 2)
        runBlocking { sweep.sweep() }
        verifyOutcome(succeeded = 2)
        coEvery { redriver.backlog() } throws IllegalStateException(message, IllegalArgumentException(cause))

        val logs = capturePostingLogs { runBlocking { sweep.sweep() } }

        coVerify(exactly = 2) { redriver.redriveBatch() }
        // The initial successful tick recorded one heartbeat; the failing refresh must not advance it.
        verifyOutcome(succeeded = 2)
        verifyOutcome(2, "backlog" to 1)
        assertThat(
            meterRegistry.find("openbank.card.processing.ledger.posting.unposted").gauge()!!.value(),
        ).isEqualTo(4.0)
        assertThat(
            meterRegistry.find("openbank.card.processing.ledger.posting.exhausted").gauge()!!.value(),
        ).isEqualTo(2.0)
        assertThat(logs).isNotEmpty()
        assertThat(
            logs.any {
                it.text.contains("ledger posting backlog refresh failed (failureType=IllegalStateException)")
            },
        ).isTrue()
        assertThat(logs.any { it.text.contains("re-drove 2 ledger posting(s)") }).isTrue()
        assertThat(logs.map { it.text }.joinToString()).doesNotContain(message, cause)
        assertThat(logs.mapNotNull { it.thrown }).isEmpty()
    }

    @Test
    fun `a backlog cancellation propagates after re-drive without recording success`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } returns RedriveBatch(RedriveResult(posted = 2))
        coEvery { redriver.backlog() } throws CancellationException("shutdown")

        assertThatThrownBy { runBlocking { sweep.sweep() } }.isInstanceOf(CancellationException::class.java)

        coVerify(exactly = 1) { redriver.redriveBatch() }
        verify { liveness wasNot Called }
    }

    @Test
    fun `a clean tick records the heartbeat`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } returns RedriveBatch(RedriveResult(posted = 2))
        coEvery { redriver.backlog() } returns PostingBacklog(0, 0)

        sweep.sweep()

        verifyOutcome(succeeded = 2)
    }

    @Test
    fun `an unconfirmed posting does not count as a confirmed posting`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } returns RedriveBatch(RedriveResult(posted = 1, unknown = 1, failed = 1))
        coEvery { redriver.backlog() } returns PostingBacklog(2, 0)

        sweep.sweep()

        verifyOutcome(1, "posting" to 1, "unconfirmed" to 1)
    }

    @Test
    fun `a later batch failure retains confirmed postings and refreshes the backlog`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } returns
            RedriveBatch(RedriveResult(posted = 1), IllegalStateException("synthetic failure"))
        coEvery { redriver.backlog() } returns PostingBacklog(2, 0)

        sweep.sweep()

        coVerify(exactly = 1) { redriver.backlog() }
        verifyOutcome(1, "redrive" to 1)
    }

    @Test
    fun `unapplied ledger confirmations do not contribute to liveness`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } returns RedriveBatch(RedriveResult(stale = 1, recordFailed = 1))
        coEvery { redriver.backlog() } returns PostingBacklog(2, 0)

        sweep.sweep()

        verifyOutcome(0, "stale" to 1, "record" to 1)
    }

    @Test
    fun `disabled ledger postings are failed units and do not record liveness success`(): Unit = runBlocking {
        coEvery { redriver.redriveBatch() } returns RedriveBatch(RedriveResult(skippedDisabled = 1))
        coEvery { redriver.backlog() } returns PostingBacklog(1, 0)
        val realMetrics = DomainMetrics().apply { registryInstance = registry }
        val realSweep = LedgerPostingRedriveSweep(redriver, realMetrics, registry).also {
            it.registerLiveness(StartupEvent())
        }

        realSweep.sweep()

        val outcome = meterRegistry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW)
            .counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG))
            .isEqualTo(WorkflowOutcome.Failed.metricValue)
        assertThat(outcome.count()).isEqualTo(1.0)
        assertThat(
            meterRegistry.find(WorkflowLivenessMetrics.UNITS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW)
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, WorkflowOutcome.Failed.metricValue)
                .tag(WorkflowLivenessMetrics.REASON_TAG, "disabled")
                .counter()?.count(),
        ).isEqualTo(1.0)
        assertThat(
            meterRegistry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW)
                .gauge()?.value(),
        ).isEqualTo(0.0)
    }

    private fun verifyOutcome(succeeded: Int, vararg failures: Pair<String, Int>) {
        val expected = listOf("posting", "unconfirmed", "stale", "record", "disabled", "redrive", "backlog")
            .associateWith { 0 } + failures
        verify(exactly = 1) { liveness.recordRun(succeeded = succeeded, failedByReason = expected) }
    }

    private companion object {
        const val WORKFLOW = "card-processing-ledger-posting-redrive"
    }
}
