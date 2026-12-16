// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing

import com.openbank.billing.application.port.out.BillableAccountDiscoveryPort
import com.openbank.billing.application.port.out.BillableAccountsPage
import com.openbank.billing.application.port.out.CloseJobRunPort
import com.openbank.billing.application.usecase.BillingCycleService
import com.openbank.billing.application.usecase.BillingCycleService.CycleOutcome
import com.openbank.billing.infrastructure.scheduler.BillingCloseJobs
import com.openbank.billing.infrastructure.scheduler.BillingCycleScheduler
import com.openbank.libs.close.CloseJobRun
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Optional

/**
 * Unit coverage for [BillingCycleScheduler] (ADR-0143 phase 2c): the `yyyy-MM` cycle-id
 * derivation from an injected [Clock] (never `Instant.now()` directly — ADR-0100), and the
 * disabled/no-accounts-configured no-op guards that keep this scheduler safe by default.
 */
class BillingCycleSchedulerTest {

    @Test
    fun `cycleIdFor derives the calendar month from the date`() {
        assertThat(BillingCycleScheduler.cycleIdFor(LocalDate.parse("2026-07-01"))).isEqualTo("2026-07")
        assertThat(BillingCycleScheduler.cycleIdFor(LocalDate.parse("2026-12-31"))).isEqualTo("2026-12")
        assertThat(BillingCycleScheduler.cycleIdFor(LocalDate.parse("2027-01-01"))).isEqualTo("2027-01")
    }

    @Test
    fun `disabled scheduler never calls runCycle`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val scheduler = BillingCycleScheduler().apply {
            billingCycleService = cycleService
            clock = Clock.fixed(Instant.parse("2026-07-15T03:00:00Z"), ZoneOffset.UTC)
            enabled = false
            accountIdsCsv = Optional.of("acc-1,acc-2")
            currency = "CZK"
        }

        scheduler.runSweep()

        coVerify(exactly = 0) { cycleService.runCycleWithOutcome(any(), any(), any(), any()) }
    }

    @Test
    fun `no configured accounts is a safe no-op even when enabled`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val scheduler = BillingCycleScheduler().apply {
            billingCycleService = cycleService
            clock = Clock.fixed(Instant.parse("2026-07-15T03:00:00Z"), ZoneOffset.UTC)
            enabled = true
            accountIdsCsv = Optional.empty()
            currency = "CZK"
        }

        scheduler.runSweep()

        coVerify(exactly = 0) { cycleService.runCycleWithOutcome(any(), any(), any(), any()) }
    }

    @Test
    fun `enabled with configured accounts runs the cycle for the clock-derived cycleId`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        coEvery { cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY") } returns
            CycleOutcome(2, 0)
        val scheduler = BillingCycleScheduler().apply {
            billingCycleService = cycleService
            clock = Clock.fixed(Instant.parse("2026-07-15T03:00:00Z"), ZoneOffset.UTC)
            enabled = true
            accountIdsCsv = Optional.of(" acc-1 , acc-2 ,")
            currency = "CZK"
        }

        scheduler.runSweep()

        coVerify(exactly = 1) {
            cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY")
        }
    }

    // ── Discovered sweep (ADR-0143 / issue #548 follow-up) ────────────────────────────────

    private fun discoveryScheduler(
        cycleService: BillingCycleService,
        discovery: BillableAccountDiscoveryPort,
        csv: Optional<String> = Optional.empty(),
        discoveryOn: Boolean = true,
    ) = BillingCycleScheduler().apply {
        billingCycleService = cycleService
        clock = Clock.fixed(Instant.parse("2026-07-15T03:00:00Z"), ZoneOffset.UTC)
        enabled = true
        accountIdsCsv = csv
        currency = "CZK"
        discoveryEnabled = discoveryOn
        discoveryPageSize = 2
        accountDiscovery = discovery
    }

    @Test
    fun `discovered sweep pages through active accounts, one cycle per page`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()
        coEvery { discovery.activeAccounts(2, null) } returns
            BillableAccountsPage(listOf("acc-1", "acc-2"), nextCursor = "c1")
        coEvery { discovery.activeAccounts(2, "c1") } returns
            BillableAccountsPage(listOf("acc-3"), nextCursor = null)
        coEvery { cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY") } returns
            CycleOutcome(2, 0)
        coEvery { cycleService.runCycleWithOutcome("2026-07", listOf("acc-3"), "CZK", "MONTHLY") } returns
            CycleOutcome(1, 0)

        discoveryScheduler(cycleService, discovery).runSweep()

        coVerify(exactly = 1) {
            cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY")
        }
        coVerify(exactly = 1) {
            cycleService.runCycleWithOutcome("2026-07", listOf("acc-3"), "CZK", "MONTHLY")
        }
    }

    @Test
    fun `operator-configured CSV wins over discovery`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()
        coEvery { cycleService.runCycleWithOutcome("2026-07", listOf("acc-9"), "CZK", "MONTHLY") } returns
            CycleOutcome(1, 0)

        discoveryScheduler(cycleService, discovery, csv = Optional.of("acc-9")).runSweep()

        coVerify(exactly = 1) {
            cycleService.runCycleWithOutcome("2026-07", listOf("acc-9"), "CZK", "MONTHLY")
        }
        coVerify(exactly = 0) { discovery.activeAccounts(any(), any()) }
    }

    @Test
    fun `discovery off and no CSV stays a safe no-op`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()

        discoveryScheduler(cycleService, discovery, discoveryOn = false).runSweep()

        coVerify(exactly = 0) { cycleService.runCycleWithOutcome(any(), any(), any(), any()) }
        coVerify(exactly = 0) { discovery.activeAccounts(any(), any()) }
    }

    @Test
    fun `a cycle with a failed assessment records one degraded run without advancing liveness`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()
        coEvery { cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY") } returns
            CycleOutcome(processed = 1, failed = 1)
        val scheduler = discoveryScheduler(cycleService, discovery, csv = Optional.of("acc-1,acc-2"))
        val recorded = slot<CloseJobRun>()
        scheduler.closeJobRuns = mockk<CloseJobRunPort>().also { port ->
            every { port.record(capture(recorded)) } returns Uni.createFrom().item(Unit)
        }
        val registry = registerLiveness(scheduler)

        scheduler.runSweep()

        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, BillingCycleScheduler.WORKFLOW_NAME)
            .counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(outcome.count()).isEqualTo(1.0)
        val success = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, BillingCycleScheduler.WORKFLOW_NAME)
            .gauge()?.value()
        assertThat(success).isEqualTo(0.0)
        assertThat(recorded.captured.itemsProcessed).isEqualTo(1)
        assertThat(recorded.captured.refused).isEqualTo(1)
        assertThat(recorded.captured.refusalReason).isEqualTo(BillingCloseJobs.REASON_ACCOUNTS_FAILED)
    }

    @Test
    fun `a failed page read aborts the sweep without throwing`(): Unit = runBlocking {
        val cycleService = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()
        coEvery { discovery.activeAccounts(2, null) } returns
            BillableAccountsPage(listOf("acc-1", "acc-2"), nextCursor = "c1")
        coEvery { discovery.activeAccounts(2, "c1") } throws IllegalStateException("account-service unreachable")
        coEvery { cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY") } returns
            CycleOutcome(2, 0)

        discoveryScheduler(cycleService, discovery).runSweep()

        // The first page was processed; the failure stopped the sweep (idempotent monthly retry)
        // and did not propagate out of the @Scheduled entrypoint.
        coVerify(exactly = 1) {
            cycleService.runCycleWithOutcome("2026-07", listOf("acc-1", "acc-2"), "CZK", "MONTHLY")
        }
    }

    @Test
    fun `close evidence failure with processed accounts is degraded and does not refresh liveness`() {
        assertCloseEvidenceFailure(CycleOutcome(processed = 1, failed = 0), WorkflowOutcome.Degraded)
    }

    @Test
    fun `close evidence failure without processed accounts is failed and does not refresh liveness`() {
        assertCloseEvidenceFailure(CycleOutcome(processed = 0, failed = 0), WorkflowOutcome.Failed)
    }

    private fun assertCloseEvidenceFailure(outcome: CycleOutcome, expected: WorkflowOutcome) {
        val cycleService = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()
        coEvery { cycleService.runCycleWithOutcome(any(), any(), any(), any()) } returns outcome
        val scheduler = discoveryScheduler(cycleService, discovery, csv = Optional.of("acc-1"))
        scheduler.closeJobRuns = mockk<CloseJobRunPort>().also { port ->
            every { port.record(any()) } returns Uni.createFrom().failure(IllegalStateException("evidence store down"))
        }
        val registry = registerLiveness(scheduler)
        Thread.sleep(1_100)
        val ageBefore = lastSuccessAge(registry)

        runBlocking { scheduler.runSweep() }

        val recordedOutcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, BillingCycleScheduler.WORKFLOW_NAME)
            .counters().single()
        assertThat(recordedOutcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo(expected.metricValue)
        assertThat(recordedOutcome.count()).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.UNITS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, BillingCycleScheduler.WORKFLOW_NAME)
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, WorkflowOutcome.Failed.metricValue)
                .tag(WorkflowLivenessMetrics.REASON_TAG, "close_evidence")
                .counter()?.count(),
        ).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, BillingCycleScheduler.WORKFLOW_NAME)
                .gauge()?.value(),
        ).isEqualTo(0.0)
        assertThat(lastSuccessAge(registry)).isGreaterThanOrEqualTo(ageBefore)
    }

    private fun lastSuccessAge(registry: MeterRegistry): Double = registry
        .find(WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, BillingCycleScheduler.WORKFLOW_NAME)
        .gauge()!!.value()

    private fun registerLiveness(scheduler: BillingCycleScheduler): MeterRegistry {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        scheduler.apply {
            domainMetrics = DomainMetrics().apply { registryInstance = instance }
            onStart(StartupEvent())
        }
        return registry
    }
}
