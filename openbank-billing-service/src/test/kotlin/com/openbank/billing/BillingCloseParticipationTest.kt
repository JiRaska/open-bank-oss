// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing

import com.openbank.billing.application.port.out.BillableAccountDiscoveryPort
import com.openbank.billing.application.port.out.BillableAccountsPage
import com.openbank.billing.application.port.out.BillingCloseEvidencePort
import com.openbank.billing.application.port.out.CloseJobRunPort
import com.openbank.billing.application.port.out.CycleFeePostings
import com.openbank.billing.application.usecase.BillingCycleService
import com.openbank.billing.application.usecase.BillingCycleService.CycleOutcome
import com.openbank.billing.infrastructure.scheduler.BillingCloseJobs
import com.openbank.billing.infrastructure.scheduler.BillingCloseParticipationScheduler
import com.openbank.billing.infrastructure.scheduler.BillingCycleScheduler
import com.openbank.libs.close.CloseJobRun
import com.openbank.libs.close.CloseOutcome
import com.openbank.libs.close.CloseParticipationReport
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
 * ADR-0342 participant side for billing: the cycle is due only on the days its cron fires; a due day
 * is RAN only once the sweep recorded its run AND no fee of the cycle is still pending.
 * Missing work, pending fees, failed accounts, an aborted sweep and FAILED fees report REFUSED,
 * revoking any earlier positive report. Evidence uses the Prague accounting day billed for.
 */
class BillingCloseParticipationTest {

    private class Runs : CloseJobRunPort {
        val rows = linkedMapOf<Pair<LocalDate, String>, CloseJobRun>()
        private val obligations = linkedMapOf<LocalDate, Set<String>>()
        override fun requiredJobs(
            from: LocalDate,
            to: LocalDate,
            scheduled: Map<LocalDate, Set<String>>,
        ): Uni<Map<LocalDate, Set<String>>> {
            scheduled.forEach { (day, jobs) -> obligations[day] = obligations[day].orEmpty() + jobs }
            return Uni.createFrom().item(obligations.filterKeys { it in from..to })
        }

        override fun record(run: CloseJobRun): Uni<Unit> {
            rows[run.businessDate to run.job] = run
            return Uni.createFrom().item(Unit)
        }

        override fun findBetween(from: LocalDate, to: LocalDate): Uni<List<CloseJobRun>> =
            Uni.createFrom().item(rows.values.filter { it.businessDate in from..to })
    }

    private val runs = Runs()
    private var postings = CycleFeePostings(pending = 0, posted = 0, failed = 0)
    private val postingsAsked = mutableListOf<String>()
    private val delivered = mutableListOf<CloseParticipationReport>()

    // 2026-07-03T10:00Z: monthly reporting covers 2026-06-01 .. 2026-07-02; cycles fire on each 1st.
    private val clock = Clock.fixed(Instant.parse("2026-07-03T10:00:00Z"), ZoneOffset.UTC)
    private val today = LocalDate.of(2026, 7, 3)
    private val cycleDay = LocalDate.of(2026, 7, 1)

    private fun reporter(
        enabled: Boolean = true,
        registry: MeterRegistry = SimpleMeterRegistry(),
        rejectedDay: LocalDate? = null,
    ) = BillingCloseParticipationScheduler(
        evidence = object : BillingCloseEvidencePort, CloseJobRunPort by runs {
            override fun postingsFor(cycleId: String): Uni<CycleFeePostings> {
                postingsAsked += cycleId
                return Uni.createFrom().item(
                    if (cycleId == "2026-07") postings else CycleFeePostings(0, 0, 0),
                )
            }
        },
        sink = { participant, report ->
            assertThat(participant).isEqualTo(BillingCloseJobs.PARTICIPANT)
            if (report.businessDate == rejectedDay) {
                Uni.createFrom().failure(IllegalStateException("ledger unavailable"))
            } else {
                delivered += report
                Uni.createFrom().item(Unit)
            }
        },
        meterRegistry = registry,
        clock = clock,
        domainMetrics = domainMetrics(registry),
        cycleEnabled = enabled,
        cycleCron = "0 0 3 1 * ?",
        lookbackDays = 3,
    )

    private fun domainMetrics(registry: MeterRegistry? = null): DomainMetrics {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns (registry != null)
        if (registry != null) every { instance.get() } returns registry
        return DomainMetrics().apply { registryInstance = instance }
    }

    private fun cycleRan(items: Int = 2, refused: Int = 0, reason: String? = null) {
        runs.record(CloseJobRun(cycleDay, BillingCloseJobs.CYCLE, items, 0, refused, reason, clock.instant()))
    }

    private fun reportFor(day: LocalDate) = delivered.single { it.businessDate == day }

    @Test
    fun `one rejected report degrades a tick that also delivered reports`() {
        val registry = SimpleMeterRegistry()
        val scheduler = reporter(registry = registry, rejectedDay = cycleDay)
        scheduler.onStart(StartupEvent())

        scheduler.reportRecentDays().await().indefinitely()

        assertThat(delivered).isNotEmpty()
        val workflow = "billing-close-participation"
        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow).counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(outcome.count()).isEqualTo(1.0)
        val success = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow).gauge()?.value()
        assertThat(success).isEqualTo(0.0)
    }

    @Test
    fun `an observed missing job stays required in a new reporter with scheduling off`() {
        reporter().reportDays(today).await().indefinitely()
        assertThat(delivered.last { it.businessDate == cycleDay }.outcome).isEqualTo(CloseOutcome.REFUSED)
        reporter(enabled = false).reportDays(today).await().indefinitely()
        assertThat(delivered.last { it.businessDate == cycleDay }.outcome).isEqualTo(CloseOutcome.REFUSED)
        runs.record(CloseJobRun(cycleDay, BillingCloseJobs.CYCLE, 1, 0, 0, null, clock.instant()))
            .await().indefinitely()
        reporter(enabled = false).reportDays(today).await().indefinitely()
        assertThat(delivered.last { it.businessDate == cycleDay }.outcome).isEqualTo(CloseOutcome.RAN)
    }

    @Test
    fun `the cycle is due only on the day its cron fires, and never when the sweep is off`() {
        assertThat(reporter().isDue(cycleDay)).isTrue()
        assertThat(reporter().isDue(LocalDate.of(2026, 7, 2))).isFalse()
        assertThat(reporter(enabled = false).isDue(cycleDay)).isFalse()
    }

    @Test
    fun `days the cycle is not due are SKIPPED`() {
        reporter().reportDays(today).await().indefinitely()
        assertThat(reportFor(LocalDate.of(2026, 6, 30)).outcome).isEqualTo(CloseOutcome.SKIPPED)
        assertThat(reportFor(LocalDate.of(2026, 7, 2)).outcome).isEqualTo(CloseOutcome.SKIPPED)
    }

    @Test
    fun `a due day whose cycle has not run is REFUSED, so the ledger holds it`() {
        reporter().reportDays(today).await().indefinitely()
        assertThat(reportFor(cycleDay).outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(reportFor(cycleDay).reason).isEqualTo("BILLING_CYCLE_INCOMPLETE")
        assertThat(reportFor(cycleDay).exercisedJobs).isEmpty()
        assertThat(reportFor(LocalDate.of(2026, 6, 1)).outcome).isEqualTo(CloseOutcome.REFUSED)
    }

    @Test
    fun `a cycle whose fees are still pending in the outbox is REFUSED`() {
        cycleRan()
        postings = CycleFeePostings(pending = 1, posted = 1, failed = 0)

        reporter().reportDays(today).await().indefinitely()

        assertThat(reportFor(cycleDay).outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(reportFor(cycleDay).reason).isEqualTo("BILLING_FEES_PENDING")
        assertThat(reportFor(cycleDay).journalsPosted).isZero()
        assertThat(reportFor(cycleDay).exercisedJobs).isEmpty()
        assertThat(postingsAsked).containsOnly("2026-06", "2026-07")
    }

    @Test
    fun `pending fees revoke an earlier RAN with a stable source receipt`() {
        cycleRan(items = 2)
        postings = CycleFeePostings(pending = 0, posted = 3, failed = 0)
        val scheduler = reporter()
        scheduler.reportDays(today).await().indefinitely()
        val earlier = reportFor(cycleDay)
        assertThat(earlier.outcome).isEqualTo(CloseOutcome.RAN)

        postings = CycleFeePostings(pending = 1, posted = 3, failed = 0)
        scheduler.reportDays(today).await().indefinitely()
        val refused = delivered.last { it.businessDate == cycleDay }
        assertThat(refused.outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(refused.reason).isEqualTo("BILLING_FEES_PENDING")
        assertThat(refused.sourceRunId).isNotEqualTo(earlier.sourceRunId).matches("[a-f0-9]{64}")
        assertThat(refused.journalsPosted).isZero()
        assertThat(refused.itemsProcessed).isZero()
        assertThat(refused.exercisedJobs).isEmpty()

        val sent = delivered.count { it.businessDate == cycleDay }
        scheduler.reportDays(today).await().indefinitely()
        assertThat(delivered.count { it.businessDate == cycleDay }).isEqualTo(sent)
        assertThat(delivered.last { it.businessDate == cycleDay }.sourceRunId).isEqualTo(refused.sourceRunId)
    }

    @Test
    fun `disabling the sweep cannot hide pending fees on its run day or a later day`() {
        cycleRan()
        postings = CycleFeePostings(pending = 1, posted = 0, failed = 0)

        reporter(enabled = false).reportDays(today).await().indefinitely()

        for (day in listOf(cycleDay, cycleDay.plusDays(1))) {
            assertThat(reportFor(day).outcome).isEqualTo(CloseOutcome.REFUSED)
            assertThat(reportFor(day).reason).isEqualTo("BILLING_FEES_PENDING")
            assertThat(reportFor(day).journalsPosted).isZero()
            assertThat(reportFor(day).exercisedJobs).isEmpty()
        }
    }

    @Test
    fun `disabling the sweep cannot hide failed fees on its run day or a later day`() {
        cycleRan()
        postings = CycleFeePostings(pending = 0, posted = 0, failed = 1)

        reporter(enabled = false).reportDays(today).await().indefinitely()

        assertThat(reportFor(cycleDay).outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(reportFor(cycleDay).reason).contains(BillingCloseJobs.REASON_FEES_NOT_POSTED)
        assertThat(reportFor(cycleDay.plusDays(1)).outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(reportFor(cycleDay.plusDays(1)).reason).isEqualTo("BILLING_FEES_FAILED")
    }

    @Test
    fun `a completed historical cycle remains RAN with the sweep disabled and other days SKIPPED`() {
        cycleRan()
        postings = CycleFeePostings(pending = 0, posted = 2, failed = 0)

        reporter(enabled = false).reportDays(today).await().indefinitely()

        assertThat(reportFor(cycleDay).outcome).isEqualTo(CloseOutcome.RAN)
        assertThat(reportFor(cycleDay).journalsPosted).isEqualTo(2)
        assertThat(reportFor(cycleDay.plusDays(1)).outcome).isEqualTo(CloseOutcome.SKIPPED)
    }

    @Test
    fun `posted fees without a completed source cycle refuse completion even with the sweep disabled`() {
        postings = CycleFeePostings(pending = 0, posted = 1, failed = 0)

        reporter(enabled = false).reportDays(today).await().indefinitely()

        assertThat(reportFor(cycleDay).outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(reportFor(cycleDay).reason).isEqualTo("BILLING_FEES_WITHOUT_COMPLETED_CYCLE")
        assertThat(reportFor(cycleDay).exercisedJobs).isEmpty()
    }

    @Test
    fun `a non cycle day gets a fresh stable skip receipt when its pending monthly fees complete`() {
        cycleRan()
        val scheduler = reporter(enabled = false)
        scheduler.reportDays(today).await().indefinitely()
        val day = cycleDay.plusDays(1)
        val earlier = reportFor(day)
        assertThat(earlier.outcome).isEqualTo(CloseOutcome.SKIPPED)

        postings = CycleFeePostings(pending = 1, posted = 0, failed = 0)
        scheduler.reportDays(today).await().indefinitely()
        val refused = delivered.last { it.businessDate == day }
        assertThat(refused.outcome).isEqualTo(CloseOutcome.REFUSED)

        postings = CycleFeePostings(pending = 0, posted = 1, failed = 0)
        scheduler.reportDays(today).await().indefinitely()
        val skipped = delivered.last { it.businessDate == day }
        assertThat(skipped.outcome).isEqualTo(CloseOutcome.SKIPPED)
        assertThat(skipped.sourceRunId).isNotEqualTo(refused.sourceRunId).matches("[a-f0-9]{64}")
        assertThat(skipped.sourceRunId).isNotEqualTo(earlier.sourceRunId)
        assertThat(skipped.exercisedJobs).isEmpty()

        scheduler.reportDays(today).await().indefinitely()
        assertThat(delivered.count { it.businessDate == day }).isEqualTo(3)
    }

    @Test
    fun `a finished cycle with every fee booked is RAN with the booked journals`() {
        cycleRan(items = 2)
        postings = CycleFeePostings(pending = 0, posted = 3, failed = 0)

        reporter().reportDays(today).await().indefinitely()

        val report = reportFor(cycleDay)
        assertThat(report.outcome).isEqualTo(CloseOutcome.RAN)
        assertThat(report.journalsPosted).isEqualTo(3)
        assertThat(report.itemsProcessed).isEqualTo(2)
    }

    @Test
    fun `a fee the ledger refused into a closed day makes the day REFUSED`() {
        cycleRan(items = 2)
        postings = CycleFeePostings(pending = 0, posted = 2, failed = 1)

        reporter().reportDays(today).await().indefinitely()

        val report = reportFor(cycleDay)
        assertThat(report.outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(report.journalsPosted).isZero()
        assertThat(report.reason).contains("1 ${BillingCloseJobs.REASON_FEES_NOT_POSTED}")
    }

    @Test
    fun `accounts that failed to assess make the day REFUSED even when every fee posted`() {
        cycleRan(items = 1, refused = 1, reason = BillingCloseJobs.REASON_ACCOUNTS_FAILED)
        postings = CycleFeePostings(pending = 0, posted = 1, failed = 0)

        reporter().reportDays(today).await().indefinitely()

        assertThat(reportFor(cycleDay).outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(reportFor(cycleDay).reason).contains(BillingCloseJobs.REASON_ACCOUNTS_FAILED)
    }

    // ── what the sweep records ──────────────────────────────────────────────────────────────

    private fun sweep(
        clockAt: Clock,
        csv: String?,
        discovery: BillableAccountDiscoveryPort? = null,
        svc: BillingCycleService,
    ) = BillingCycleScheduler().apply {
        billingCycleService = svc
        clock = clockAt
        enabled = true
        accountIdsCsv = Optional.ofNullable(csv)
        currency = "CZK"
        discoveryEnabled = discovery != null
        discoveryPageSize = 2
        if (discovery != null) accountDiscovery = discovery
        domainMetrics = domainMetrics()
        closeJobRuns = runs
    }

    @Test
    fun `a sweep just after Prague midnight bills and records the Prague day, not the UTC date`(): Unit = runBlocking {
        // 2026-06-30T22:30Z is 00:30 on 2026-07-01 in Prague: the UTC date is still June.
        val pastMidnight = Clock.fixed(Instant.parse("2026-06-30T22:30:00Z"), ZoneOffset.UTC)
        val svc = mockk<BillingCycleService>()
        coEvery { svc.runCycleWithOutcome(any(), any(), any(), any()) } returns CycleOutcome(1, 0)

        sweep(pastMidnight, "acc-1", svc = svc).runSweep()

        coVerify(exactly = 1) { svc.runCycleWithOutcome("2026-07", listOf("acc-1"), "CZK", "MONTHLY") }
        assertThat(runs.rows.keys).containsExactly(cycleDay to BillingCloseJobs.CYCLE)
    }

    @Test
    fun `failed accounts are recorded as a refusal with a fixed category`(): Unit = runBlocking {
        val svc = mockk<BillingCycleService>()
        coEvery { svc.runCycleWithOutcome(any(), any(), any(), any()) } returns CycleOutcome(processed = 1, failed = 2)

        sweep(Clock.fixed(Instant.parse("2026-07-01T01:00:00Z"), ZoneOffset.UTC), "a,b,c", svc = svc).runSweep()

        val row = runs.rows.getValue(cycleDay to BillingCloseJobs.CYCLE)
        assertThat(row.itemsProcessed).isEqualTo(1)
        assertThat(row.refused).isEqualTo(2)
        assertThat(row.refusalReason).isEqualTo(BillingCloseJobs.REASON_ACCOUNTS_FAILED)
    }

    @Test
    fun `an aborted discovered sweep is recorded as a refusal, never a clean run`(): Unit = runBlocking {
        val svc = mockk<BillingCycleService>()
        val discovery = mockk<BillableAccountDiscoveryPort>()
        coEvery { discovery.activeAccounts(2, null) } returns BillableAccountsPage(listOf("a", "b"), nextCursor = "c1")
        coEvery { discovery.activeAccounts(2, "c1") } throws IllegalStateException("account-service unreachable")
        coEvery { svc.runCycleWithOutcome(any(), any(), any(), any()) } returns CycleOutcome(2, 0)

        sweep(Clock.fixed(Instant.parse("2026-07-01T01:00:00Z"), ZoneOffset.UTC), null, discovery, svc).runSweep()

        val row = runs.rows.getValue(cycleDay to BillingCloseJobs.CYCLE)
        assertThat(row.refused).isEqualTo(1)
        assertThat(row.refusalReason).isEqualTo(BillingCloseJobs.REASON_SWEEP_ABORTED)
        assertThat(row.refusalReason).doesNotContain("unreachable")
    }

    // ── catch-up for a missed cycle (#13709 review) ─────────────────────────────────────────

    private fun catchUpScheduler(clockAt: Clock, svc: BillingCycleService) =
        sweep(clockAt, "acc-1", svc = svc).apply { cron = "0 0 3 1 * ?" }

    @Test
    fun `a cycle missed on the 1st is caught up on the 2nd and filed under the due day`(): Unit = runBlocking {
        // 2026-07-02T08:00Z: the 03:00 Prague firing on 1 July has passed and no run is recorded.
        val svc = mockk<BillingCycleService>()
        coEvery { svc.runCycleWithOutcome(any(), any(), any(), any()) } returns CycleOutcome(1, 0)
        val s = catchUpScheduler(Clock.fixed(Instant.parse("2026-07-02T08:00:00Z"), ZoneOffset.UTC), svc)

        s.catchUp()

        coVerify(exactly = 1) { svc.runCycleWithOutcome("2026-07", listOf("acc-1"), "CZK", "MONTHLY") }
        assertThat(runs.rows.keys).containsExactly(cycleDay to BillingCloseJobs.CYCLE)
    }

    @Test
    fun `a cycle that already ran this month is not run again`(): Unit = runBlocking {
        cycleRan()
        val svc = mockk<BillingCycleService>()
        val s = catchUpScheduler(Clock.fixed(Instant.parse("2026-07-02T08:00:00Z"), ZoneOffset.UTC), svc)

        s.catchUp()

        coVerify(exactly = 0) { svc.runCycleWithOutcome(any(), any(), any(), any()) }
    }

    @Test
    fun `before this month's firing there is nothing to catch up`(): Unit = runBlocking {
        // 2026-07-01T00:30Z is 02:30 in Prague: the 03:00 firing has not happened; last month's has.
        val svc = mockk<BillingCycleService>()
        val s = catchUpScheduler(Clock.fixed(Instant.parse("2026-07-01T00:30:00Z"), ZoneOffset.UTC), svc)

        assertThat(s.missedDueDay()).isNull()
        s.catchUp()
        coVerify(exactly = 0) { svc.runCycleWithOutcome(any(), any(), any(), any()) }
    }
}
