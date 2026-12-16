// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.treasury.application.port.`in`.AccrualRun
import com.openbank.treasury.application.port.`in`.TreasuryDealUseCase
import com.openbank.treasury.application.port.out.AccountingDayClosedException
import com.openbank.treasury.application.port.out.DayCompletionRepository
import com.openbank.treasury.domain.model.DayStep
import com.openbank.treasury.domain.model.DayStepRecord
import com.openbank.treasury.domain.model.DayStepStatus
import com.openbank.treasury.infrastructure.close.RecordingCloseEvidence
import com.openbank.treasury.infrastructure.close.TreasuryCloseJobs
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class InterestAccrualSchedulerTest {

    private val deals = mockk<TreasuryDealUseCase>()
    private val evidence = RecordingCloseEvidence()
    private val budget = Duration.ofMinutes(20)

    private fun scheduler(clock: Clock) =
        InterestAccrualScheduler(deals, DomainMetrics(), clock, true, evidence, budget, 3)

    private fun metrics(registry: MeterRegistry) = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
            every { instance.isResolvable } returns true
            every { instance.get() } returns registry
        }
    }

    private fun assertNoOutcomeOrSuccess(registry: MeterRegistry) {
        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .counters(),
        ).isEmpty()
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .gauge()?.value(),
        ).isEqualTo(0.0)
    }

    @Test
    fun `an assessed deal and an exhausted budget produce degraded liveness`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
                every { instance.isResolvable } returns true
                every { instance.get() } returns registry
            }
        }
        val job = InterestAccrualScheduler(deals, metrics, CLOCK, true, evidence, budget, 3)
        job.registerLiveness(mockk())
        coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(0, emptyList(), deals = 1, unassessed = 2)

        job.run()

        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "degraded")
                .counter()?.count(),
        ).isEqualTo(1.0)
        assertThat(evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL).refused).isEqualTo(2)
    }

    @Test
    fun `day completion evidence failure is failed work and does not refresh liveness`() {
        assertEvidenceFailure(
            AccrualRun(0, emptyList()),
            WorkflowOutcome.Failed,
            closeEvidenceDown = false,
            "day_completion",
        )
    }

    @Test
    fun `both evidence failures with assessed deals are degraded and do not refresh liveness`() {
        assertEvidenceFailure(
            AccrualRun(1, emptyList(), deals = 1),
            WorkflowOutcome.Degraded,
            closeEvidenceDown = true,
            "day_completion",
            "close_evidence",
        )
    }

    private fun assertEvidenceFailure(
        run: AccrualRun,
        expected: WorkflowOutcome,
        closeEvidenceDown: Boolean,
        vararg reasons: String,
    ) {
        val registry = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
                every { instance.isResolvable } returns true
                every { instance.get() } returns registry
            }
        }
        val recorder = Recorder().apply { fail = true }
        evidence.recordDown = closeEvidenceDown
        val job = InterestAccrualScheduler(deals, metrics, CLOCK, true, evidence, budget, 3, recorder)
        job.registerLiveness(mockk())
        coEvery { deals.accrueInterest(any(), any()) } returns run
        Thread.sleep(1_100)
        val ageBefore = lastSuccessAge(registry)

        runBlocking { job.run() }

        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
            .counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo(expected.metricValue)
        assertThat(outcome.count()).isEqualTo(1.0)
        reasons.forEach { reason ->
            assertThat(
                registry.find(WorkflowLivenessMetrics.UNITS)
                    .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                    .tag(WorkflowLivenessMetrics.OUTCOME_TAG, WorkflowOutcome.Failed.metricValue)
                    .tag(WorkflowLivenessMetrics.REASON_TAG, reason)
                    .counter()?.count(),
            ).isEqualTo(1.0)
        }
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .gauge()?.value(),
        ).isEqualTo(0.0)
        assertThat(lastSuccessAge(registry)).isGreaterThanOrEqualTo(ageBefore)
    }

    private fun lastSuccessAge(registry: MeterRegistry): Double = registry
        .find(WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
        .gauge()!!.value()

    private fun accruesThrough(at: String, expected: String): Unit = runBlocking {
        coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(0, emptyList())
        val clock = Clock.fixed(Instant.parse(at), ZoneOffset.UTC)
        scheduler(clock).run()
        coVerify(exactly = 1) { deals.accrueInterest(LocalDate.parse(expected), Instant.parse(at).plus(budget)) }
        // The evidence is filed under the same Prague day the pass accrued for.
        assertThat(evidence.started.keys).containsExactly(LocalDate.parse(expected) to TreasuryCloseJobs.ACCRUAL)
    }

    @Test
    fun `after 22 00 UTC in summer accrual runs through the Prague day`() {
        accruesThrough("2026-07-15T22:30:00Z", "2026-07-16")
    }

    @Test
    fun `after 23 00 UTC in winter accrual runs through the Prague day`() {
        accruesThrough("2026-01-15T23:30:00Z", "2026-01-16")
    }

    private class Recorder : DayCompletionRepository {
        val records = mutableListOf<DayStepRecord>()
        var fail = false

        override suspend fun record(r: DayStepRecord) {
            if (fail) error("day completion store down")
            records += r
        }

        override suspend fun day(date: LocalDate) = records.filter { it.date == date }

        override suspend fun between(from: LocalDate, to: LocalDate) =
            records.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
    }

    private fun recordedAfter(run: AccrualRun): DayStepRecord = runBlocking {
        coEvery { deals.accrueInterest(any(), any()) } returns run
        val recorder = Recorder()
        val clock = Clock.fixed(Instant.parse("2026-03-16T10:00:00Z"), ZoneOffset.UTC)
        InterestAccrualScheduler(deals, DomainMetrics(), clock, true, evidence, budget, 3, recorder).run()
        recorder.records.single()
    }

    @Test
    fun `a pass the ledger refused only because the day is closed records ACCRUALS as REFUSED`() {
        val r = recordedAfter(AccrualRun(3, listOf(AccountingDayClosedException("closed"))))
        assertThat(r.step).isEqualTo(DayStep.ACCRUALS)
        assertThat(r.date).isEqualTo(LocalDate.parse("2026-03-16"))
        assertThat(r.status).isEqualTo(DayStepStatus.REFUSED)
        assertThat(r.refused).isEqualTo(1)
        assertThat(r.journals).isEqualTo(3)
    }

    @Test
    fun `any other failure wins over a refusal and the step is FAILED, a clean pass DONE`() {
        val mixed = recordedAfter(
            AccrualRun(0, listOf(AccountingDayClosedException("closed"), IllegalStateException("boom"))),
        )
        assertThat(mixed.status).isEqualTo(DayStepStatus.FAILED)
        assertThat(mixed.refused).isEqualTo(1)
        assertThat(recordedAfter(AccrualRun(2, emptyList())).status).isEqualTo(DayStepStatus.DONE)
    }

    @Test
    fun `a typed closed-day refusal is also close evidence under its own category`(): Unit = runBlocking {
        coEvery { deals.accrueInterest(any(), any()) } returns
            AccrualRun(0, listOf(AccountingDayClosedException("closed")), deals = 1)
        scheduler(CLOCK).run()
        assertThat(evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL).refusalReason)
            .contains("1 ${TreasuryCloseJobs.REASON_DAY_CLOSED}")
    }

    @Test
    fun `a complete pass records RAN evidence and clears its in-flight marker`(): Unit = runBlocking {
        coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(3, emptyList(), deals = 2)
        scheduler(CLOCK).run()
        val run = evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL)
        assertThat(run.refused).isZero()
        assertThat(run.itemsProcessed).isEqualTo(2)
        assertThat(evidence.inFlight).isEmpty()
    }

    @Test
    fun `a deal the ledger refused with ACCOUNTING_DAY_CLOSED is recorded REFUSED under its own category`(): Unit =
        runBlocking {
            coEvery { deals.accrueInterest(any(), any()) } returns
                AccrualRun(0, listOf(closedDay(), IllegalStateException("other")), deals = 3)
            scheduler(CLOCK).run()
            val run = evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL)
            assertThat(run.refused).isEqualTo(2)
            assertThat(run.refusalReason)
                .contains("1 ${TreasuryCloseJobs.REASON_DAY_CLOSED}")
                .contains("1 ${TreasuryCloseJobs.REASON_DEAL_FAILED}")
        }

    @Test
    fun `a deal deferred by a posting intent refuses the DAY but not the pass's liveness or healing`(): Unit =
        runBlocking {
            coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(1, emptyList(), deals = 2, deferred = 1)
            scheduler(CLOCK).run()
            val run = evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL)
            assertThat(run.refused).isEqualTo(1)
            assertThat(run.refusalReason).isEqualTo("1 ${TreasuryCloseJobs.REASON_ACCRUAL_DEFERRED}")
        }

    @Test
    fun `a pass that ran out of budget with deals left is REFUSED`(): Unit = runBlocking {
        coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(1, emptyList(), deals = 1, unassessed = 4)
        scheduler(CLOCK).run()
        val run = evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL)
        assertThat(run.refused).isEqualTo(4)
        assertThat(run.refusalReason).contains(TreasuryCloseJobs.REASON_ACCRUAL_UNFINISHED)
    }

    @Test
    fun `a pass that throws is recorded REFUSED`(): Unit = runBlocking {
        coEvery { deals.accrueInterest(any(), any()) } throws IllegalStateException("boom")
        scheduler(CLOCK).run()
        assertThat(evidence.runs.getValue(DAY to TreasuryCloseJobs.ACCRUAL).refusalReason)
            .isEqualTo(TreasuryCloseJobs.REASON_PASS_FAILED)
    }

    @Test
    fun `a fatal pass error escapes without failed outcome or close evidence`() {
        val registry = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
                every { instance.isResolvable } returns true
                every { instance.get() } returns registry
            }
        }
        val job = InterestAccrualScheduler(deals, metrics, CLOCK, true, evidence, budget, 3)
        job.registerLiveness(mockk())
        val fatal = AssertionError("fatal pass failure")
        coEvery { deals.accrueInterest(any(), any()) } throws fatal

        assertThatThrownBy { runBlocking { job.run() } }.isSameAs(fatal)
        assertThat(evidence.runs).isEmpty()
        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .counters(),
        ).isEmpty()
    }

    @Test
    fun `whole-pass evidence write propagates cancellation and fatal errors`() {
        listOf<Throwable>(CancellationException("cancel evidence"), AssertionError("fatal evidence")).forEach { fatal ->
            val evidence = RecordingCloseEvidence().apply { recordFailure = { fatal } }
            val job = InterestAccrualScheduler(deals, DomainMetrics(), CLOCK, true, evidence, budget, 3)
            coEvery { deals.accrueInterest(any(), any()) } throws IllegalStateException("pass failed")

            assertPropagated(fatal) { job.run() }
            assertThat(evidence.runs).isEmpty()
        }
    }

    @Test
    fun `fatal earlier-day evidence write escapes before any outcome or liveness refresh`() {
        listOf<Throwable>(CancellationException("cancel healing"), AssertionError("fatal healing")).forEach { fatal ->
            assertFatalHealingFailure(AccrualRun(0, emptyList()), fatal) { evidence ->
                evidence.recordFailure = { run -> if (run.businessDate < DAY) fatal else null }
            }
        }
    }

    @Test
    fun `fatal completed-run healing read escapes before any outcome or liveness refresh`() {
        listOf<Throwable>(
            CancellationException("cancel healing read"),
            AssertionError("fatal healing read"),
        ).forEach { fatal ->
            assertFatalHealingFailure(AccrualRun(0, emptyList()), fatal) { evidence ->
                evidence.findBetweenFailure = fatal
            }
        }
    }

    @Test
    fun `fatal in-flight healing read escapes before any outcome or liveness refresh`() {
        listOf<Throwable>(
            CancellationException("cancel in-flight read"),
            AssertionError("fatal in-flight read"),
        ).forEach { fatal ->
            assertFatalHealingFailure(AccrualRun(0, emptyList()), fatal) { evidence ->
                evidence.inFlightBetweenFailure = fatal
            }
        }
    }

    @Test
    fun `fatal healing read does not publish succeeded for a non-empty clean pass`() {
        val fatal = AssertionError("fatal non-empty healing read")
        assertFatalHealingFailure(AccrualRun(1, emptyList(), deals = 1), fatal) { evidence ->
            evidence.findBetweenFailure = fatal
        }
    }

    private fun assertFatalHealingFailure(
        accrual: AccrualRun,
        fatal: Throwable,
        inject: (RecordingCloseEvidence) -> Unit,
    ) {
        val registry = SimpleMeterRegistry()
        val evidence = RecordingCloseEvidence().also(inject)
        val job = InterestAccrualScheduler(deals, metrics(registry), CLOCK, true, evidence, budget, 3)
        job.registerLiveness(mockk())
        coEvery { deals.accrueInterest(any(), any()) } returns accrual

        assertPropagated(fatal) { job.run() }
        assertNoOutcomeOrSuccess(registry)
    }

    private fun assertPropagated(fatal: Throwable, call: suspend () -> Unit) {
        val thrown = catchThrowable { runBlocking { call() } }
        // Coroutine stack-trace recovery may copy the failure and retain the original as its cause.
        assertThat(if (thrown === fatal) thrown else thrown?.cause).isSameAs(fatal)
    }

    @Test
    fun `ordinary earlier-day evidence write failure fails an empty clean pass without refreshing liveness`() {
        assertOrdinaryHealingWriteFailure(AccrualRun(0, emptyList()), WorkflowOutcome.Failed)
    }

    @Test
    fun `ordinary earlier-day evidence write failure degrades a non-empty clean pass without refreshing liveness`() {
        assertOrdinaryHealingWriteFailure(AccrualRun(1, emptyList(), deals = 1), WorkflowOutcome.Degraded)
    }

    private fun assertOrdinaryHealingWriteFailure(accrual: AccrualRun, expected: WorkflowOutcome) {
        refused(DAY.minusDays(1))
        val registry = SimpleMeterRegistry()
        evidence.recordFailure = { run ->
            if (run.businessDate < DAY) IllegalStateException("healing write down") else null
        }
        val job = InterestAccrualScheduler(deals, metrics(registry), CLOCK, true, evidence, budget, 3)
        job.registerLiveness(mockk())
        coEvery { deals.accrueInterest(any(), any()) } returns accrual

        runBlocking { job.run() }

        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, expected.metricValue)
                .counter()?.count(),
        ).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.UNITS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, WorkflowOutcome.Failed.metricValue)
                .tag(WorkflowLivenessMetrics.REASON_TAG, "healing")
                .counter()?.count(),
        ).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                .gauge()?.value(),
        ).isEqualTo(0.0)
    }

    @Test
    fun `ordinary healing read failure is classified without refreshing liveness`() {
        listOf(
            AccrualRun(0, emptyList()) to WorkflowOutcome.Failed,
            AccrualRun(1, emptyList(), deals = 1) to WorkflowOutcome.Degraded,
        ).forEach { (accrual, expected) ->
            val registry = SimpleMeterRegistry()
            val evidence = RecordingCloseEvidence().apply {
                findBetweenFailure = IllegalStateException("healing store down")
            }
            val job = InterestAccrualScheduler(deals, metrics(registry), CLOCK, true, evidence, budget, 3)
            job.registerLiveness(mockk())
            coEvery { deals.accrueInterest(any(), any()) } returns accrual

            runBlocking { job.run() }

            assertThat(
                registry.find(WorkflowLivenessMetrics.OUTCOMES)
                    .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                    .tag(WorkflowLivenessMetrics.OUTCOME_TAG, expected.metricValue)
                    .counter()?.count(),
            ).isEqualTo(1.0)
            assertThat(
                registry.find(WorkflowLivenessMetrics.UNITS)
                    .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                    .tag(WorkflowLivenessMetrics.OUTCOME_TAG, WorkflowOutcome.Failed.metricValue)
                    .tag(WorkflowLivenessMetrics.REASON_TAG, "healing")
                    .counter()?.count(),
            ).isEqualTo(1.0)
            assertThat(
                registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                    .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-interest-accrual")
                    .gauge()?.value(),
            ).isEqualTo(0.0)
        }
    }

    @Test
    fun `no marker, no pass - running unmarked could let an earlier RAN be reported`(): Unit = runBlocking {
        evidence.markerDown = true
        scheduler(CLOCK).run()
        coVerify(exactly = 0) { deals.accrueInterest(any(), any()) }
        assertThat(evidence.runs).isEmpty()
    }

    private fun closedDay() = WebApplicationException(
        Response.status(409).entity("""{"code":"ACCOUNTING_DAY_CLOSED","message":"day is LOCKED"}""").build(),
    )

    // --- #13882 review item 6: a later complete pass heals earlier REFUSED / unrecorded days -------

    private fun refused(day: LocalDate) {
        evidence.runs[day to TreasuryCloseJobs.ACCRUAL] = com.openbank.libs.close.CloseJobRun(
            day,
            TreasuryCloseJobs.ACCRUAL,
            1,
            0,
            2,
            "2 ${TreasuryCloseJobs.REASON_ACCRUAL_UNFINISHED}",
            CLOCK.instant().minus(Duration.ofDays(1)),
        )
    }

    @Test
    fun `a complete pass after midnight re-records an earlier REFUSED day and an unrecorded day as RAN`(): Unit =
        runBlocking {
            refused(DAY.minusDays(1))
            coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(2, emptyList(), deals = 3)
            scheduler(CLOCK).run()
            assertThat(evidence.runs.getValue(DAY.minusDays(1) to TreasuryCloseJobs.ACCRUAL).refused).isZero()
            assertThat(evidence.runs.getValue(DAY.minusDays(2) to TreasuryCloseJobs.ACCRUAL).refused).isZero()
        }

    @Test
    fun `an incomplete pass heals nothing`(): Unit = runBlocking {
        refused(DAY.minusDays(1))
        coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(0, emptyList(), deals = 1, unassessed = 1)
        scheduler(CLOCK).run()
        assertThat(evidence.runs.getValue(DAY.minusDays(1) to TreasuryCloseJobs.ACCRUAL).refused).isEqualTo(2)
    }

    @Test
    fun `a day whose own pass is still live is not healed under it`(): Unit = runBlocking {
        refused(DAY.minusDays(1))
        evidence.inFlight[DAY.minusDays(1) to TreasuryCloseJobs.ACCRUAL] = CLOCK.instant().minusSeconds(60)
        coEvery { deals.accrueInterest(any(), any()) } returns AccrualRun(0, emptyList(), deals = 1)
        scheduler(CLOCK).run()
        assertThat(evidence.inFlight).containsKey(DAY.minusDays(1) to TreasuryCloseJobs.ACCRUAL)
        assertThat(evidence.runs.getValue(DAY.minusDays(1) to TreasuryCloseJobs.ACCRUAL).refused).isEqualTo(2)
    }

    private companion object {
        val CLOCK: Clock = Clock.fixed(Instant.parse("2026-10-20T08:00:00Z"), ZoneOffset.UTC)
        val DAY: LocalDate = LocalDate.parse("2026-10-20")
    }
}
