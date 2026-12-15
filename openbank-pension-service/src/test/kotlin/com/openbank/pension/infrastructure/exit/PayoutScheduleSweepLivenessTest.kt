// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.infrastructure.exit

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.pension.application.exit.ExitWorkflowLauncher
import com.openbank.pension.application.exit.PayoutService
import com.openbank.pension.application.exit.workflow.RegularPayoutWorkflow
import com.openbank.pension.domain.exit.PayoutRequest
import com.openbank.pension.infrastructure.exit.temporal.TemporalExitWorkflowLauncher
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowOptions
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class PayoutScheduleSweepLivenessTest {
    private val registry = SimpleMeterRegistry()
    private val payouts = mockk<PayoutService>()
    private val launcher = mockk<ExitWorkflowLauncher>(relaxed = true)

    private fun scheduler(
        interval: String = "30m",
        workflowLauncher: ExitWorkflowLauncher = launcher,
    ): PayoutScheduleSweep {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        val metrics = DomainMetrics().apply { registryInstance = instance }
        return PayoutScheduleSweep(payouts, workflowLauncher, Clock.systemUTC(), registry, metrics, interval)
    }

    private fun gauge(name: String): Double = registry.find(name)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "pension-payout-schedule-sweep")
        .gauge()!!.value()

    @Test
    fun `registration reports configured cadence and no successful run yet`() {
        scheduler()
        assertThat(gauge(WorkflowLivenessMetrics.EXPECTED_INTERVAL_SECONDS)).isEqualTo(1800.0)
        assertThat(gauge(WorkflowLivenessMetrics.SUCCESS_RECORDED)).isZero()
    }

    @Test
    fun `a disabled schedule publishes no heartbeat`() {
        listOf("off", "OFF", "disabled", "DISABLED").forEach { interval ->
            scheduler(interval)
            assertThat(registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED).gauge()).isNull()
            assertThat(registry.find(WorkflowLivenessMetrics.EXPECTED_INTERVAL_SECONDS).gauge()).isNull()
        }
    }

    @Test
    fun `an empty successful sweep records a heartbeat`(): Unit = runBlocking {
        coEvery { payouts.overdue(any()) } returns emptyList()
        val scheduler = scheduler()
        scheduler.sweep()
        assertThat(gauge(WorkflowLivenessMetrics.SUCCESS_RECORDED)).isEqualTo(1.0)
        verify(exactly = 0) { launcher.startPayoutIfAbsent(any()) }
        assertOutcome("nothing_to_do")
    }

    @Test
    fun `a completed workflow restart records success`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val payout = mockk<PayoutRequest>()
        every { payout.id } returns id
        coEvery { payouts.overdue(any()) } returns listOf(payout)
        every { launcher.startPayoutIfAbsent(id) } returns true
        val scheduler = scheduler()
        scheduler.sweep()
        assertThat(gauge(WorkflowLivenessMetrics.SUCCESS_RECORDED)).isEqualTo(1.0)
        verify(exactly = 1) { launcher.startPayoutIfAbsent(id) }
        assertOutcome("succeeded")
    }

    @Test
    fun `a failed repository read does not record success`(): Unit = runBlocking {
        coEvery { payouts.overdue(any()) } throws IllegalStateException("repository unavailable")
        val scheduler = scheduler()
        assertThat(runCatching { scheduler.sweep() }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(gauge(WorkflowLivenessMetrics.SUCCESS_RECORDED)).isZero()
        verify(exactly = 0) { launcher.startPayoutIfAbsent(any()) }
        assertOutcome("failed")
    }

    @Test
    fun `a failed workflow restart does not record success`(): Unit = runBlocking {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val payout = mockk<PayoutRequest>()
        every { payout.id } returns id
        coEvery { payouts.overdue(any()) } returns listOf(payout)
        every { launcher.startPayoutIfAbsent(id) } throws IllegalStateException("workflow unavailable")
        val scheduler = scheduler()
        assertThat(runCatching { scheduler.sweep() }.exceptionOrNull()).isInstanceOf(IllegalStateException::class.java)
        assertThat(gauge(WorkflowLivenessMetrics.SUCCESS_RECORDED)).isZero()
        verify(exactly = 1) { launcher.startPayoutIfAbsent(id) }
        assertOutcome("failed")
    }

    @Test
    fun `an already running payout does not count as a new launch`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val payout = mockk<PayoutRequest>()
        every { payout.id } returns id
        coEvery { payouts.overdue(any()) } returns listOf(payout)
        val client = mockk<WorkflowClient>()
        every { client.newWorkflowStub(RegularPayoutWorkflow::class.java, any<WorkflowOptions>()) } throws
            WorkflowExecutionAlreadyStarted(WorkflowExecution.getDefaultInstance(), "RegularPayoutWorkflow", null)
        val temporalLauncher = TemporalExitWorkflowLauncher(client, "test-pension-exit")

        scheduler(workflowLauncher = temporalLauncher).sweep()

        verify(exactly = 1) {
            client.newWorkflowStub(
                RegularPayoutWorkflow::class.java,
                match<WorkflowOptions> { it.workflowId == "pension-payout-$id" },
            )
        }
        assertOutcome("nothing_to_do")
    }

    @Test
    fun `a later launch failure records degradation after an accepted start`(): Unit = runBlocking {
        val first = mockk<PayoutRequest>()
        val second = mockk<PayoutRequest>()
        every { first.id } returns UUID.randomUUID()
        every { second.id } returns UUID.randomUUID()
        coEvery { payouts.overdue(any()) } returns listOf(first, second)
        every { launcher.startPayoutIfAbsent(first.id) } returns true
        val failure = IllegalStateException("workflow unavailable")
        every { launcher.startPayoutIfAbsent(second.id) } throws failure
        val scheduler = scheduler()

        assertThat(runCatching { scheduler.sweep() }.exceptionOrNull()).isSameAs(failure)
        assertThat(gauge(WorkflowLivenessMetrics.SUCCESS_RECORDED)).isZero()
        assertOutcome("degraded")
    }

    @Test
    fun `cancellation propagates without recording an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("sweep cancelled")
        coEvery { payouts.overdue(any()) } throws cancelled
        val scheduler = scheduler()

        assertThat(runCatching { scheduler.sweep() }.exceptionOrNull()).isSameAs(cancelled)
        assertThat(outcomes()).isEmpty()
    }

    private fun assertOutcome(expected: String) {
        val outcome = outcomes().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo(expected)
        assertThat(outcome.count()).isEqualTo(1.0)
    }

    private fun outcomes() = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "pension-payout-schedule-sweep").counters()
}
