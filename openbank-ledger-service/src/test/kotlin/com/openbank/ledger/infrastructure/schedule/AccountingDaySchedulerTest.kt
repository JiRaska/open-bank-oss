// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.schedule

import com.openbank.ledger.application.port.`in`.AccountingDayUseCase
import com.openbank.ledger.application.port.`in`.CloseParticipationUseCase
import com.openbank.ledger.application.port.`in`.OpenAccountingDayCommand
import com.openbank.ledger.application.port.`in`.TransitionAccountingDayCommand
import com.openbank.ledger.application.port.out.AccountingDayRepository
import com.openbank.ledger.application.port.out.TieOutRunRepository
import com.openbank.ledger.application.usecase.CloseParticipantsConfig
import com.openbank.ledger.domain.model.AccountingDayRecord
import com.openbank.ledger.domain.model.AccountingDayStatus
import com.openbank.ledger.domain.model.CloseCompleteness
import com.openbank.ledger.domain.model.CloseParticipantsPendingException
import com.openbank.ledger.domain.model.CloseParticipationRecord
import com.openbank.ledger.domain.model.ParticipationOutcome
import com.openbank.ledger.domain.model.TieOutRunRecord
import com.openbank.ledger.domain.model.TieOutRunStatus
import com.openbank.ledger.infrastructure.persistence.repository.JournalReadWatermark
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.observability.WorkflowOutcome
import com.openbank.libs.testing.lock.NoOpClusterLock
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger as JulLogger

/**
 * Behaviour of the accounting-day reconciler (ADR-0207 increment 2) against a fixed clock.
 *
 * These tests call [AccountingDayScheduler.reconcile] directly, which supplies a coroutine
 * context the real Quarkus scheduler does not — so they prove the RECONCILE LOGIC only, never
 * that the cron dispatches (#2187's lesson). The dispatch half lives in
 * LedgerSchedulerVertxContextIT, which shrinks the cron and waits for a scheduler-driven row.
 */
class AccountingDaySchedulerTest {

    // 2026-08-07 10:00 Prague (08:00Z) — "today" for every test below is 2026-08-07.
    private val fixedInstant = Instant.parse("2026-08-07T08:00:00Z")
    private val accountingClock = AccountingClock.bank(Clock.fixed(fixedInstant, ZoneOffset.UTC))
    private val today: LocalDate = LocalDate.of(2026, 8, 7)

    private val dayRepository = mockk<AccountingDayRepository>()
    private val tieOutRuns = mockk<TieOutRunRepository>()
    private val useCase = mockk<AccountingDayUseCase>(relaxed = true)
    private val tieOutRunner = mockk<TieOutScheduler>(relaxed = true)
    private val participation = mockk<CloseParticipationUseCase>()
    private var participantsMode = CloseParticipantsConfig.MODE_OFF

    private val participantsConfig = object : CloseParticipantsConfig {
        override fun participantsMode(): String = participantsMode
        override fun participants(): Map<String, CloseParticipantsConfig.Participant> = emptyMap()
    }

    private val scheduler = AccountingDayScheduler(
        dayRepository,
        tieOutRuns,
        useCase,
        accountingClock,
        NoOpClusterLock(),
        maxCatchUpDays = 7,
        stuckCutoffHours = 8,
    ).apply {
        domainMetrics = noOpDomainMetrics()
        meterRegistry = SimpleMeterRegistry()
        tieOutScheduler = tieOutRunner
        closeParticipation = participation
        closeParticipantsConfig = participantsConfig
    }

    init {
        every { participation.declaredParticipants() } returns setOf("interest")
    }

    private fun noOpDomainMetrics(): DomainMetrics {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns false
        return DomainMetrics().apply { registryInstance = instance }
    }

    private fun registerRealLiveness(): SimpleMeterRegistry {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        scheduler.domainMetrics = DomainMetrics().apply { registryInstance = instance }
        scheduler.meterRegistry = registry
        scheduler.onStart(StartupEvent())
        return registry
    }

    private fun assertFailedWithoutLivenessSuccess(registry: SimpleMeterRegistry) {
        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, AccountingDayScheduler.WORKFLOW_NAME)
            .counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG))
            .isEqualTo(WorkflowOutcome.Failed.metricValue)
        assertThat(outcome.count()).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.UNITS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, AccountingDayScheduler.WORKFLOW_NAME)
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, WorkflowOutcome.Failed.metricValue)
                .tag(WorkflowLivenessMetrics.REASON_TAG, "participant_hold")
                .counter()?.count(),
        ).isEqualTo(1.0)
        assertThat(
            registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, AccountingDayScheduler.WORKFLOW_NAME)
                .gauge()?.value(),
        ).isEqualTo(0.0)
    }

    private fun day(date: LocalDate, status: AccountingDayStatus, cutoffAt: Instant? = null) = AccountingDayRecord(
        id = UUID.randomUUID(),
        businessDate = date,
        status = status,
        openedAt = Instant.parse("2026-08-06T23:00:00Z"),
        openedBy = "system:accounting-day-scheduler",
        cutoffAt = cutoffAt,
        version = if (status == AccountingDayStatus.OPEN) 0 else 1,
    )

    private fun tieOutRun(asOf: LocalDate, status: TieOutRunStatus, runAt: Instant) = TieOutRunRecord(
        id = UUID.randomUUID(),
        asOf = asOf,
        runAt = runAt,
        status = status,
        accountsChecked = 4,
        breaks = if (status == TieOutRunStatus.BREAK) 1 else 0,
        errors = if (status == TieOutRunStatus.ERROR) 1 else 0,
        startedAt = runAt,
        journalCount = 0,
        journalFingerprint = "a".repeat(64),
    )

    private fun noDaysInAnyStatus() {
        coEvery { dayRepository.findInStatus(any()) } returns emptyList()
    }

    @Test
    fun `one failed day does not cancel later steps and the tick is degraded`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        scheduler.domainMetrics = DomainMetrics().apply { registryInstance = instance }
        scheduler.meterRegistry = registry
        scheduler.onStart(StartupEvent())
        val yesterday = today.minusDays(1)
        coEvery { dayRepository.findLatest() } returns day(yesterday, AccountingDayStatus.OPEN)
        noDaysInAnyStatus()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns
            listOf(day(yesterday, AccountingDayStatus.OPEN))
        coEvery { useCase.open(any()) } throws IllegalStateException("opening failed")

        scheduler.reconcile()

        coVerify(exactly = 1) { useCase.transition(any()) }
        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, AccountingDayScheduler.WORKFLOW_NAME)
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "degraded")
                .counter()?.count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `first tick ever opens only the current accounting day`(): Unit = runBlocking {
        coEvery { dayRepository.findLatest() } returns null
        noDaysInAnyStatus()

        scheduler.reconcile()

        coVerify(exactly = 1) { useCase.open(OpenAccountingDayCommand(today, "system:accounting-day-scheduler")) }
        coVerify(exactly = 0) { useCase.transition(any()) }
    }

    @Test
    fun `gap since the latest known day is opened oldest first and bounded`(): Unit = runBlocking {
        // Latest row is 12 days back — only the OLDEST 7 of the missing days open this tick, so
        // a long outage heals forward instead of stranding the oldest gap (TieOutScheduler shape).
        coEvery { dayRepository.findLatest() } returns day(today.minusDays(12), AccountingDayStatus.TIED_OUT)
        noDaysInAnyStatus()

        scheduler.reconcile()

        val expected = (11 downTo 5).map { today.minusDays(it.toLong()) }
        expected.forEach { date ->
            coVerify(exactly = 1) {
                useCase.open(OpenAccountingDayCommand(date, "system:accounting-day-scheduler"))
            }
        }
        coVerify(exactly = 0) { useCase.open(OpenAccountingDayCommand(today, "system:accounting-day-scheduler")) }
    }

    @Test
    fun `open day the clock moved past goes to CUTOFF and today stays OPEN`(): Unit = runBlocking {
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns listOf(
            day(today.minusDays(1), AccountingDayStatus.OPEN),
            day(today, AccountingDayStatus.OPEN),
        )
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns emptyList()

        scheduler.reconcile()

        coVerify(exactly = 1) {
            useCase.transition(
                TransitionAccountingDayCommand(
                    today.minusDays(1),
                    AccountingDayStatus.CUTOFF,
                    "system:accounting-day-scheduler",
                ),
            )
        }
        coVerify(exactly = 0) {
            useCase.transition(match { it.businessDate == today })
        }
    }

    @Test
    fun `CUTOFF day with an OK tie-out after its cutoff is tied out`(): Unit = runBlocking {
        val yesterday = today.minusDays(1)
        val cutoffAt = Instant.parse("2026-08-06T22:05:00Z")
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns listOf(
            day(yesterday, AccountingDayStatus.CUTOFF, cutoffAt = cutoffAt),
        )
        coEvery { tieOutRuns.findLatestFor(yesterday) } returns
            tieOutRun(yesterday, TieOutRunStatus.OK, runAt = Instant.parse("2026-08-07T04:00:00Z"))

        scheduler.reconcile()

        coVerify(exactly = 1) {
            useCase.transition(
                TransitionAccountingDayCommand(
                    yesterday,
                    AccountingDayStatus.TIED_OUT,
                    "system:accounting-day-scheduler",
                ),
            )
        }
    }

    /** Yesterday in CUTOFF with an OK post-cutoff tie-out: only the participant check can hold it. */
    private fun yesterdayEligibleForTieOut(): LocalDate {
        val yesterday = today.minusDays(1)
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns listOf(
            day(yesterday, AccountingDayStatus.CUTOFF, cutoffAt = Instant.parse("2026-08-06T22:05:00Z")),
        )
        coEvery { tieOutRuns.findLatestFor(yesterday) } returns
            tieOutRun(yesterday, TieOutRunStatus.OK, runAt = Instant.parse("2026-08-07T04:00:00Z"))
        coEvery { participation.completeness(yesterday) } returns
            CloseCompleteness(yesterday, expected = setOf("interest"), reported = emptyMap())
        return yesterday
    }

    @Test
    fun `late completed product work requires a fresh tie-out before the day can advance`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_ENFORCE
        val yesterday = yesterdayEligibleForTieOut()
        coEvery { participation.completeness(yesterday) } returns CloseCompleteness(
            yesterday,
            setOf("interest"),
            mapOf(
                "interest" to CloseParticipationRecord(
                    yesterday, "interest", ParticipationOutcome.RAN, 2, 2, null,
                    "service-account-openbank-interest", Instant.parse("2026-08-07T05:00:00Z"), false,
                ),
            ),
        )

        scheduler.reconcile()

        coVerify(exactly = 1) { tieOutRunner.runTieOutFor(yesterday) }
        coVerify(exactly = 0) { useCase.transition(any()) }
        coEvery { tieOutRuns.findLatestFor(yesterday) } returns
            tieOutRun(yesterday, TieOutRunStatus.OK, Instant.parse("2026-08-07T06:00:00Z"))
        scheduler.reconcile()
        coVerify(exactly = 1) { useCase.transition(match { it.to == AccountingDayStatus.TIED_OUT }) }
    }

    @Test
    fun `a changed journal set with the same count requires fresh proof`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_ENFORCE
        val yesterday = yesterdayEligibleForTieOut()
        val watermark = mockk<JournalReadWatermark>()
        scheduler.journalWatermark = watermark
        coEvery { watermark.populationThrough(yesterday) } returns
            com.openbank.ledger.infrastructure.persistence.repository.JournalPopulation(0, "b".repeat(64))
        coEvery { participation.completeness(yesterday) } returns CloseCompleteness(
            yesterday,
            setOf("interest"),
            mapOf(
                "interest" to CloseParticipationRecord(
                    yesterday, "interest", ParticipationOutcome.RAN, 1, 1, null,
                    "service-account-openbank-interest", Instant.parse("2026-08-07T03:00:00Z"), false,
                ),
            ),
        )
        val proof = tieOutRun(yesterday, TieOutRunStatus.OK, Instant.parse("2026-08-07T04:00:00Z"))
        coEvery { tieOutRuns.findLatestFor(yesterday) } returns proof

        scheduler.reconcile()

        coVerify(exactly = 1) { tieOutRunner.runTieOutFor(yesterday) }
        coVerify(exactly = 0) { useCase.transition(any()) }
        coEvery { tieOutRuns.findLatestFor(yesterday) } returns
            proof.copy(journalCount = 0L, journalFingerprint = "b".repeat(64))

        scheduler.reconcile()

        coVerify(exactly = 1) { tieOutRunner.runTieOutFor(yesterday) }
        coVerify(exactly = 1) {
            useCase.transition(match { it.businessDate == yesterday && it.to == AccountingDayStatus.TIED_OUT })
        }
    }

    @Test
    fun `ENFORCE holds a tied-out-eligible day while a declared participant is missing`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_ENFORCE
        yesterdayEligibleForTieOut()

        scheduler.reconcile()

        coVerify(exactly = 0) { useCase.transition(any()) }
        assertThat(
            scheduler.meterRegistry.counter(
                AccountingDayScheduler.PARTICIPANTS_DECISIONS,
                "outcome",
                "held",
                "mode",
                "enforce",
            ).count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `ENFORCE holds a day whose only participant REFUSED - the interest was not posted`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_ENFORCE
        val yesterday = yesterdayEligibleForTieOut()
        coEvery { participation.completeness(yesterday) } returns CloseCompleteness(
            yesterday,
            expected = setOf("interest"),
            reported = mapOf(
                "interest" to CloseParticipationRecord(
                    yesterday, "interest", ParticipationOutcome.REFUSED, 0, 3, "3 posting(s) refused",
                    "service-account-openbank-interest", Instant.parse("2026-08-07T01:30:00Z"), false,
                ),
            ),
        )

        scheduler.reconcile()

        coVerify(exactly = 0) { useCase.transition(any()) }
    }

    @Test
    fun `a CR LF in a participant name cannot forge a log line in the completeness warning`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_SHADOW
        val yesterday = yesterdayEligibleForTieOut()
        coEvery { participation.completeness(yesterday) } returns
            CloseCompleteness(yesterday, expected = setOf("interest\r\nFORGED level=ERROR"), reported = emptyMap())
        val lines = mutableListOf<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                lines += record.message
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val jul = JulLogger.getLogger(AccountingDayScheduler::class.java.name)
        jul.addHandler(handler)
        try {
            scheduler.reconcile()
        } finally {
            jul.removeHandler(handler)
        }
        val rendered = lines.joinToString("\n")
        assertThat(rendered).contains("interest__FORGED level=ERROR")
        assertThat(rendered).doesNotContain("\r").doesNotContain("\nFORGED")
    }

    @Test
    fun `SHADOW counts the would-hold and still ties the day out`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_SHADOW
        val yesterday = yesterdayEligibleForTieOut()

        scheduler.reconcile()

        coVerify(exactly = 1) { useCase.transition(match { it.businessDate == yesterday }) }
        assertThat(
            scheduler.meterRegistry.counter(
                AccountingDayScheduler.PARTICIPANTS_DECISIONS,
                "outcome",
                "would_hold",
                "mode",
                "shadow",
            ).count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `ENFORCE hands the declared participants to the transition so completeness is re-judged in its transaction`():
        Unit =
        runBlocking {
            participantsMode = CloseParticipantsConfig.MODE_ENFORCE
            val yesterday = yesterdayEligibleForTieOut()
            coEvery { participation.completeness(yesterday) } returns
                CloseCompleteness(yesterday, setOf("interest"), emptyMap()).let { empty ->
                    empty.copy(
                        reported = mapOf(
                            "interest" to CloseParticipationRecord(
                                yesterday, "interest", ParticipationOutcome.RAN, 0, 1, null,
                                "service-account-openbank-interest", Instant.parse("2026-08-07T01:30:00Z"), false,
                            ),
                        ),
                    )
                }

            scheduler.reconcile()

            coVerify(exactly = 1) {
                useCase.transition(
                    match {
                        it.businessDate == yesterday && it.to == AccountingDayStatus.TIED_OUT
                    },
                )
            }
        }

    @Test
    fun `participant hold records failed work without refreshing liveness`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_ENFORCE
        val registry = registerRealLiveness()
        yesterdayEligibleForTieOut()

        scheduler.reconcile()

        assertFailedWithoutLivenessSuccess(registry)
    }

    @Test
    fun `participant race records failed work without refreshing liveness`(): Unit = runBlocking {
        participantsMode = CloseParticipantsConfig.MODE_ENFORCE
        val registry = registerRealLiveness()
        val yesterday = yesterdayEligibleForTieOut()
        coEvery { participation.completeness(yesterday) } returns CloseCompleteness(
            yesterday,
            setOf("interest"),
            mapOf(
                "interest" to CloseParticipationRecord(
                    yesterday, "interest", ParticipationOutcome.RAN, 0, 1, null,
                    "service-account-openbank-interest", Instant.parse("2026-08-07T01:30:00Z"), false,
                ),
            ),
        )
        coEvery { useCase.transition(any()) } throws CloseParticipantsPendingException(setOf("interest"))

        scheduler.reconcile()

        assertFailedWithoutLivenessSuccess(registry)
    }

    @Test
    fun `a REFUSED report landing between the check and the transition holds the day and is counted`(): Unit =
        runBlocking {
            participantsMode = CloseParticipantsConfig.MODE_ENFORCE
            val yesterday = yesterdayEligibleForTieOut()
            coEvery { participation.completeness(yesterday) } returns CloseCompleteness(
                yesterday,
                setOf("interest"),
                mapOf(
                    "interest" to CloseParticipationRecord(
                        yesterday, "interest", ParticipationOutcome.RAN, 0, 1, null,
                        "service-account-openbank-interest", Instant.parse("2026-08-07T01:30:00Z"), false,
                    ),
                ),
            )
            // The repository's in-transaction re-read found the REFUSED row that overtook the check.
            coEvery { useCase.transition(any()) } throws CloseParticipantsPendingException(setOf("interest"))

            scheduler.reconcile()

            assertThat(
                scheduler.meterRegistry.counter(
                    AccountingDayScheduler.PARTICIPANTS_DECISIONS,
                    "outcome",
                    "held",
                    "mode",
                    "enforce",
                ).count(),
            ).isEqualTo(1.0)
        }

    @Test
    fun `CUTOFF day stays put on a BREAK verdict and on a pre-cutoff OK`(): Unit = runBlocking {
        val d1 = today.minusDays(2)
        val d2 = today.minusDays(1)
        val cutoffAt = Instant.parse("2026-08-06T22:05:00Z")
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns listOf(
            day(d1, AccountingDayStatus.CUTOFF, cutoffAt = cutoffAt),
            day(d2, AccountingDayStatus.CUTOFF, cutoffAt = cutoffAt),
        )
        // d1: latest verdict is BREAK. d2: OK, but recorded BEFORE the cutoff — a verdict from
        // while the day could still change proves nothing about its final figures.
        coEvery { tieOutRuns.findLatestFor(d1) } returns
            tieOutRun(d1, TieOutRunStatus.BREAK, runAt = Instant.parse("2026-08-07T04:00:00Z"))
        coEvery { tieOutRuns.findLatestFor(d2) } returns
            tieOutRun(d2, TieOutRunStatus.OK, runAt = Instant.parse("2026-08-06T04:00:00Z"))

        scheduler.reconcile()

        coVerify(exactly = 0) { useCase.transition(any()) }
    }

    @Test
    fun `stuck gauge counts only CUTOFF days over the threshold`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        scheduler.meterRegistry = registry
        scheduler.onStart(mockk(relaxed = true))

        val freshCutoff = fixedInstant.minus(Duration.ofHours(2))
        val staleCutoff = fixedInstant.minus(Duration.ofHours(9))
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns listOf(
            day(today.minusDays(1), AccountingDayStatus.CUTOFF, cutoffAt = freshCutoff),
            day(today.minusDays(2), AccountingDayStatus.CUTOFF, cutoffAt = staleCutoff),
        )
        coEvery { tieOutRuns.findLatestFor(any()) } returns null

        scheduler.reconcile()

        val gauge = registry.find("openbank.ledger.accounting_day.stuck_cutoff_days").gauge()
        assertThat(gauge).isNotNull
        assertThat(gauge!!.value()).isEqualTo(1.0)
    }

    @Test
    fun `stuck age gauge publishes one series per stuck day, so a second stuck day is visible`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        scheduler.meterRegistry = registry
        scheduler.onStart(mockk(relaxed = true))
        // Cold pod: the family is absent, not a sentinel value (CLAUDE.md, gauge at t=0).
        assertThat(registry.find(STUCK_AGE).gauges()).isEmpty()

        val first = today.minusDays(30)
        val second = today.minusDays(2)
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns listOf(
            day(first, AccountingDayStatus.CUTOFF, cutoffAt = fixedInstant.minus(Duration.ofDays(20))),
            day(second, AccountingDayStatus.CUTOFF, cutoffAt = fixedInstant.minus(Duration.ofHours(9))),
            day(today.minusDays(1), AccountingDayStatus.CUTOFF, cutoffAt = fixedInstant.minus(Duration.ofHours(2))),
        )
        coEvery { tieOutRuns.findLatestFor(any()) } returns null

        scheduler.reconcile()

        val byDate = registry.find(STUCK_AGE).gauges().associate { it.id.getTag("business_date") to it.value() }
        assertThat(byDate).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                first.toString() to Duration.ofDays(20).seconds.toDouble(),
                second.toString() to Duration.ofHours(9).seconds.toDouble(),
            ),
        )

        // The first day clears: its series is dropped on the next tick, the second remains.
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns listOf(
            day(second, AccountingDayStatus.CUTOFF, cutoffAt = fixedInstant.minus(Duration.ofHours(9))),
        )
        scheduler.reconcile()

        assertThat(registry.find(STUCK_AGE).gauges().map { it.id.getTag("business_date") })
            .containsExactly(second.toString())
    }

    @Test
    fun `one failing day does not stop the rest of the tick`(): Unit = runBlocking {
        val d1 = today.minusDays(2)
        val d2 = today.minusDays(1)
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns listOf(
            day(d1, AccountingDayStatus.OPEN),
            day(d2, AccountingDayStatus.OPEN),
        )
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns emptyList()
        coEvery {
            useCase.transition(match { it.businessDate == d1 })
        } throws IllegalStateException("concurrent transition")

        scheduler.reconcile()

        // d1 failed; d2 still transitioned.
        coVerify(exactly = 1) {
            useCase.transition(
                TransitionAccountingDayCommand(d2, AccountingDayStatus.CUTOFF, "system:accounting-day-scheduler"),
            )
        }
    }

    @Test
    fun `CUTOFF day whose only OK run predates its cutoff gets a fresh tie-out and ties out next tick`(): Unit =
        runBlocking {
            // The 2026-07-31 shape: opened and cut off late, its only run long before the cutoff.
            val late = LocalDate.of(2026, 7, 31)
            val cutoffAt = Instant.parse("2026-08-06T10:00:00Z")
            coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
            coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
            coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns
                listOf(day(late, AccountingDayStatus.CUTOFF, cutoffAt = cutoffAt))
            coEvery { tieOutRuns.findLatestFor(late) } returnsMany listOf(
                tieOutRun(late, TieOutRunStatus.OK, runAt = Instant.parse("2026-08-01T04:00:00Z")),
                tieOutRun(late, TieOutRunStatus.OK, runAt = Instant.parse("2026-08-07T07:45:00Z")),
            )

            scheduler.reconcile()
            coVerify(exactly = 1) { tieOutRunner.runTieOutFor(late) }
            coVerify(exactly = 0) { useCase.transition(any()) }

            scheduler.reconcile()
            coVerify(exactly = 1) { tieOutRunner.runTieOutFor(late) }
            coVerify(exactly = 1) {
                useCase.transition(
                    TransitionAccountingDayCommand(
                        late,
                        AccountingDayStatus.TIED_OUT,
                        "system:accounting-day-scheduler",
                    ),
                )
            }
        }

    @Test
    fun `no tie-out is requested for TIED_OUT days or for a post-cutoff BREAK`(): Unit = runBlocking {
        val d = today.minusDays(1)
        coEvery { dayRepository.findLatest() } returns day(today, AccountingDayStatus.OPEN)
        coEvery { dayRepository.findInStatus(AccountingDayStatus.OPEN) } returns emptyList()
        coEvery { dayRepository.findInStatus(AccountingDayStatus.TIED_OUT) } returns
            listOf(
                day(today.minusDays(2), AccountingDayStatus.TIED_OUT, cutoffAt = Instant.parse("2026-08-05T22:00:00Z")),
            )
        coEvery { dayRepository.findInStatus(AccountingDayStatus.CUTOFF) } returns
            listOf(day(d, AccountingDayStatus.CUTOFF, cutoffAt = Instant.parse("2026-08-06T22:00:00Z")))
        coEvery { tieOutRuns.findLatestFor(d) } returns
            tieOutRun(d, TieOutRunStatus.BREAK, runAt = Instant.parse("2026-08-07T04:00:00Z"))

        scheduler.reconcile()

        coVerify(exactly = 0) { tieOutRunner.runTieOutFor(any()) }
    }

    private companion object {
        const val STUCK_AGE = "openbank.ledger.accounting_day.stuck_cutoff_age_seconds"
    }
}
