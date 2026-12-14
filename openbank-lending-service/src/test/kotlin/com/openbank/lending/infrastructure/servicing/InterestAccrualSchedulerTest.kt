// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.servicing

import com.openbank.lending.application.port.`in`.AccrueInterestUseCase
import com.openbank.lending.domain.model.AccrualOutcome
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.function.Supplier
import kotlin.coroutines.cancellation.CancellationException

/**
 * The servicing posting loop must run the accrual pass for "today" as seen by the injected clock and
 * the configured batch size — and let a pass failure surface (the scheduler logs it; the next tick
 * retries) rather than silently swallowing it.
 */
class InterestAccrualSchedulerTest {

    private val accrual = mockk<AccrueInterestUseCase>()
    private val clock = Clock.fixed(Instant.parse("2026-07-01T04:00:00Z"), ZoneOffset.UTC)
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns recorder }
    private val runs = RecordingCloseJobRuns()
    private val scheduler =
        InterestAccrualScheduler(
            accrual,
            batchSize = 250,
            clock = clock,
            domainMetrics = metrics,
            closeJobRuns = runs,
        ).also { it.onStart(StartupEvent()) }

    @BeforeEach
    fun stubPanacheSession() {
        // The scheduler wraps the pass in Panache.withSession; no reactive session exists in a plain
        // unit test, so run the supplied work directly.
        mockkStatic(Panache::class)
        every { Panache.withSession(any<Supplier<Uni<Void>>>()) } answers {
            firstArg<Supplier<Uni<Void>>>().get()
        }
    }

    @AfterEach
    fun restorePanache() {
        unmockkStatic(Panache::class)
    }

    @Test
    fun `runs the pass for the clock's today with the configured batch size`() {
        val today = LocalDate.parse("2026-07-01")
        every { accrual.accrueDueInterest(today, 250, any(), any()) } returns
            Uni.createFrom().item(AccrualOutcome(asOf = today, installmentsAccrued = 3))

        val result = scheduler.runAccrualPass().await().indefinitely()

        assertThat(result).isNull()
        verify(exactly = 1) { accrual.accrueDueInterest(today, 250, any(), any()) }
    }

    @Test
    fun `completes quietly when nothing is due`() {
        val today = LocalDate.parse("2026-07-01")
        every { accrual.accrueDueInterest(today, 250, any(), any()) } returns
            Uni.createFrom().item(AccrualOutcome(asOf = today, installmentsAccrued = 0))

        scheduler.runAccrualPass().await().indefinitely()

        verify(exactly = 1) { accrual.accrueDueInterest(today, 250, any(), any()) }
    }

    @Test
    fun `a failing pass propagates so the scheduler tick is marked failed`() {
        every { accrual.accrueDueInterest(any(), any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("ledger down"))

        assertThatThrownBy { scheduler.runAccrualPass().await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("ledger down")
    }

    @Test
    fun `a replay does not add a committed installment to the metric`() {
        val today = LocalDate.now(clock)
        every { accrual.accrueDueInterest(today, 250, any(), any()) } returns
            Uni.createFrom().item(AccrualOutcome(today, installmentsAccrued = 1))

        scheduler.runAccrualPass().await().indefinitely()

        verify(exactly = 1) {
            recorder.recordRun(succeeded = 0, failedByReason = mapOf("truncated" to 0, "pass_failed" to 0))
        }
    }

    @Test
    fun `a failed batch retains an earlier committed installment while refusing the day`() {
        val today = LocalDate.now(clock)
        val postingFailure = IllegalStateException("later posting failed")
        every { accrual.accrueDueInterest(today, 250, any(), any()) } answers {
            val onCommitted = arg<() -> Unit>(3)
            Uni.createFrom().deferred {
                onCommitted()
                Uni.createFrom().failure<AccrualOutcome>(postingFailure)
            }
        }

        assertThatThrownBy { scheduler.runAccrualPass().await().indefinitely() }.isSameAs(postingFailure)

        assertThat(runs.runs.getValue(today to LendingCloseJobs.ACCRUAL).refusalReason)
            .isEqualTo(LendingCloseJobs.REASON_ACCRUAL_FAILED)
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("truncated" to 0, "pass_failed" to 1))
        }
    }

    @Test
    fun `cancellation leaves the in-flight marker for catch-up without writing a refusal`() {
        val today = LocalDate.now(clock)
        val cancelled = CancellationException("stopped")
        every { accrual.accrueDueInterest(today, 250, any(), any()) } returns Uni.createFrom().failure(cancelled)

        assertThatThrownBy { scheduler.runAccrualPass().await().indefinitely() }.isSameAs(cancelled)

        val key = today to LendingCloseJobs.ACCRUAL
        assertThat(runs.runs).doesNotContainKey(key)
        assertThat(runs.inFlight).containsKey(key)
        verify { recorder wasNot Called }
    }

    @Test
    fun `a truncated catch-up keeps refusal and degrades a tick that commits current work`() {
        val today = LocalDate.now(clock)
        val yesterday = today.minusDays(1)
        runs.inFlight[yesterday to LendingCloseJobs.ACCRUAL] = clock.instant().minus(java.time.Duration.ofDays(10))
        every { accrual.accrueDueInterest(yesterday, 250, any(), any()) } returns
            Uni.createFrom().item(AccrualOutcome(yesterday, installmentsAccrued = 0, truncated = true))
        every { accrual.accrueDueInterest(today, 250, any(), any()) } answers {
            val onCommitted = arg<() -> Unit>(3)
            Uni.createFrom().item(AccrualOutcome(today, installmentsAccrued = 1)).invoke { _ -> onCommitted() }
        }

        scheduler.runAccrualPass().await().indefinitely()

        assertThat(runs.runs.getValue(yesterday to LendingCloseJobs.ACCRUAL).refusalReason)
            .isEqualTo(LendingCloseJobs.REASON_ACCRUAL_TRUNCATED)
        assertThat(runs.runs.getValue(today to LendingCloseJobs.ACCRUAL).refusalReason).isNull()
        verify(exactly = 1) {
            recorder.recordRun(succeeded = 1, failedByReason = mapOf("truncated" to 1, "pass_failed" to 0))
        }
    }
}
