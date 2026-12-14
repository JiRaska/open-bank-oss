// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.schedule

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.transaction.application.workflow.BranchPaymentDispatch
import com.openbank.transaction.infrastructure.persistence.repository.PendingBranchPayments
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class BranchPaymentRecoverySchedulerTest {
    private val now = Instant.parse("2026-07-18T10:00:00Z")
    private val cutoff = now.minusSeconds(60)
    private val interval = Duration.ofSeconds(10)
    private val pending = mockk<PendingBranchPayments>()
    private val dispatch = mockk<BranchPaymentDispatch>()
    private val metrics = mockk<DomainMetrics>()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val scheduler = BranchPaymentRecoveryScheduler(
        pending,
        dispatch,
        Clock.fixed(now, ZoneOffset.UTC),
        metrics,
        interval,
        enabled = true,
    )

    @BeforeEach
    fun register() {
        every { metrics.registerWorkflowLiveness("branch-payment-recovery", interval) } returns recorder
        scheduler.register()
    }

    @Test
    fun `an empty poll reports nothing to do`(): Unit = runBlocking {
        coEvery { pending.findPending(cutoff, null) } returns emptyList()

        scheduler.recover()

        verify(exactly = 1) { recorder.recordRun(succeeded = 0) }
        coVerify(exactly = 0) { dispatch.startIfAbsent(any()) }
    }

    @Test
    fun `counts newly started workflows across pages and excludes existing workflows`(): Unit = runBlocking {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        coEvery { pending.findPending(cutoff, null) } returns listOf(first)
        coEvery { pending.findPending(cutoff, first) } returns listOf(second)
        coEvery { pending.findPending(cutoff, second) } returns emptyList()
        coEvery { dispatch.startIfAbsent(first) } returns false
        coEvery { dispatch.startIfAbsent(second) } returns true

        scheduler.recover()

        coVerify(exactly = 1) { dispatch.startIfAbsent(first) }
        coVerify(exactly = 1) { dispatch.startIfAbsent(second) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 1) }
    }

    @Test
    fun `an existing workflow requires no work`(): Unit = runBlocking {
        val existing = UUID.randomUUID()
        coEvery { pending.findPending(cutoff, null) } returns listOf(existing)
        coEvery { pending.findPending(cutoff, existing) } returns emptyList()
        coEvery { dispatch.startIfAbsent(existing) } returns false

        scheduler.recover()

        verify(exactly = 1) { recorder.recordRun(succeeded = 0) }
    }

    @Test
    fun `a later dispatch failure preserves the count of earlier starts`(): Unit = runBlocking {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val third = UUID.randomUUID()
        val failure = IllegalStateException("dispatch unavailable")
        coEvery { pending.findPending(cutoff, null) } returns listOf(first, second, third)
        coEvery { dispatch.startIfAbsent(first) } returns true
        coEvery { dispatch.startIfAbsent(second) } throws failure

        assertThat(runCatching { scheduler.recover() }.exceptionOrNull()).isSameAs(failure)

        coVerify(exactly = 1) { dispatch.startIfAbsent(first) }
        coVerify(exactly = 0) { dispatch.startIfAbsent(third) }
        verify(exactly = 1) { recorder.recordRun(succeeded = 1, failedByReason = mapOf("recovery_failed" to 1)) }
    }

    @Test
    fun `cancellation exits without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("run cancelled")
        coEvery { pending.findPending(cutoff, null) } throws cancelled

        assertThat(runCatching { scheduler.recover() }.exceptionOrNull()).isSameAs(cancelled)

        verify { recorder wasNot Called }
    }
}
