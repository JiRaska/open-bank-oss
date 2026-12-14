// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.servicing

import com.openbank.lending.application.port.`in`.AccrueInterestUseCase
import com.openbank.lending.application.port.`in`.RunProvisioningCycleUseCase
import com.openbank.lending.application.port.out.FosCommand
import com.openbank.lending.application.port.out.FosLoanOperations
import com.openbank.lending.application.port.out.FosOperation
import com.openbank.lending.application.port.out.ProvisioningCycleRunRepository
import com.openbank.lending.application.port.out.SignatureIntent
import com.openbank.lending.application.port.out.SignatureIntents
import com.openbank.lending.application.usecase.LendingService
import com.openbank.lending.domain.model.AccrualOutcome
import com.openbank.lending.domain.model.ProvisioningRunOutcome
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verifyOrder
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.function.Supplier

/**
 * ADR-0160 mechanism 3 liveness for the lending service's money-path schedulers (#3345).
 *
 * Mirrors [com.openbank.ledger.schedule.LedgerWorkflowLivenessTest]: drives the schedulers,
 * not DomainMetrics directly, so both the registration AND the recordSuccess() call are pinned.
 */
class LendingWorkflowLivenessTest {

    private fun cycleRuns(unresolvedPriorDays: Long = 0): ProvisioningCycleRunRepository = mockk {
        every { markStarted(any(), any()) } returns Uni.createFrom().item(UUID.randomUUID())
        every { markResult(any(), any(), any(), any()) } returns Uni.createFrom().item(Unit)
        every { countUnresolvedBefore(any()) } returns Uni.createFrom().item(unresolvedPriorDays)
    }

    private fun metricsOver(registry: MeterRegistry): DomainMetrics {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        return DomainMetrics().apply { registryInstance = instance }
    }

    private fun ageOf(registry: MeterRegistry, workflow: String): Double? = registry
        .find(WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
        .gauge()
        ?.value()

    private fun successRecordedOf(registry: MeterRegistry, workflow: String): Double? = registry
        .find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
        .gauge()
        ?.value()

    @BeforeEach
    fun stubPanacheSession() {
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
    fun `interest accrual registers a liveness gauge at startup and collapses its age on a successful run`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-07-01T04:00:00Z"), ZoneOffset.UTC)
        val accrual = object : AccrueInterestUseCase {
            override fun accrueDueInterest(
                asOf: LocalDate,
                limit: Int,
                deadline: Instant?,
                onCommitted: () -> Unit,
            ) =
                Uni.createFrom().item(AccrualOutcome(asOf = asOf, installmentsAccrued = 2))
        }
        val scheduler =
            InterestAccrualScheduler(
                accrual,
                batchSize = 500,
                clock = clock,
                domainMetrics = metricsOver(registry),
                closeJobRuns = RecordingCloseJobRuns(),
            )

        scheduler.onStart(StartupEvent())

        val neverRan = ageOf(registry, "lending-interest-accrual")
        assertThat(neverRan).describedAs("liveness gauge was not registered at startup").isNotNull()
        assertThat(neverRan!!)
            .describedAs("the age gauge must be seeded at registration, not at Instant.EPOCH")
            .isLessThan(BOOT_SEED_CEILING_SECONDS)
        assertThat(successRecordedOf(registry, "lending-interest-accrual")).isEqualTo(NOT_YET_SUCCEEDED)
        assertThat(
            registry.find(WorkflowLivenessMetrics.EXPECTED_INTERVAL_SECONDS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "lending-interest-accrual")
                .gauge()?.value(),
        ).isEqualTo(Duration.ofDays(1).toSeconds().toDouble())

        scheduler.runAccrualPass().await().indefinitely()

        assertThat(ageOf(registry, "lending-interest-accrual")!!)
            .describedAs("the job ran but recorded no success")
            .isLessThan(TOLERANCE_SECONDS)
    }

    @Test
    fun `interest accrual records success even when no installments were due (zero-work is a successful run)`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-07-01T04:00:00Z"), ZoneOffset.UTC)
        val accrual = object : AccrueInterestUseCase {
            override fun accrueDueInterest(
                asOf: LocalDate,
                limit: Int,
                deadline: Instant?,
                onCommitted: () -> Unit,
            ) =
                Uni.createFrom().item(AccrualOutcome(asOf = asOf, installmentsAccrued = 0))
        }
        val scheduler =
            InterestAccrualScheduler(
                accrual,
                batchSize = 500,
                clock = clock,
                domainMetrics = metricsOver(registry),
                closeJobRuns = RecordingCloseJobRuns(),
            )
        scheduler.onStart(StartupEvent())

        scheduler.runAccrualPass().await().indefinitely()

        assertThat(ageOf(registry, "lending-interest-accrual")!!)
            .describedAs("zero-work run should still record success")
            .isLessThan(TOLERANCE_SECONDS)
    }

    @Test
    fun `a failed accrual pass records no success`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-07-01T04:00:00Z"), ZoneOffset.UTC)
        val accrual = object : AccrueInterestUseCase {
            override fun accrueDueInterest(
                asOf: LocalDate,
                limit: Int,
                deadline: Instant?,
                onCommitted: () -> Unit,
            ): Uni<AccrualOutcome> =
                Uni.createFrom().failure(IllegalStateException("ledger down"))
        }
        val scheduler =
            InterestAccrualScheduler(
                accrual,
                batchSize = 500,
                clock = clock,
                domainMetrics = metricsOver(registry),
                closeJobRuns = RecordingCloseJobRuns(),
            )
        scheduler.onStart(StartupEvent())

        runCatching { scheduler.runAccrualPass().await().indefinitely() }

        assertThat(successRecordedOf(registry, "lending-interest-accrual"))
            .describedAs("a failed run must not record a success")
            .isEqualTo(NOT_YET_SUCCEEDED)
    }

    @Test
    fun `provisioning cycle registers a liveness gauge at startup and collapses its age on a successful run`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        val cycleUseCase = object : RunProvisioningCycleUseCase {
            override fun runProvisioningCycle(period: String, asOf: LocalDate, limit: Int) =
                Uni.createFrom().item(ProvisioningRunOutcome(period = period, loansAssessed = 5, journalsQueued = 3))
        }
        val scheduler =
            ProvisioningCycleScheduler(
                cycleUseCase,
                batchSize = 500,
                clock = clock,
                domainMetrics = metricsOver(registry),
                // Stubbed, not relaxed: a relaxed mockk answers a Uni-returning method with a mocked
                // Uni that never emits, so the coverage read after the drain hung the test forever
                // (CI cancelled the lending build at 45 min).
                coverage =
                mockk(relaxed = true) {
                    every { countEligibleForProvisioning() } returns Uni.createFrom().item(5L)
                    every { countUnprovisioned(any()) } returns Uni.createFrom().item(0L)
                    every { countForPeriod(any()) } returns Uni.createFrom().item(5L)
                },
                runs = cycleRuns(),
                registry = null,
                closeJobRuns = RecordingCloseJobRuns(),
            )

        scheduler.onStart(StartupEvent())

        val neverRan = ageOf(registry, "lending-provisioning-cycle")
        assertThat(neverRan).describedAs("liveness gauge was not registered at startup").isNotNull()
        assertThat(neverRan!!)
            .describedAs("the age gauge must be seeded at registration, not at Instant.EPOCH")
            .isLessThan(BOOT_SEED_CEILING_SECONDS)
        assertThat(successRecordedOf(registry, "lending-provisioning-cycle")).isEqualTo(NOT_YET_SUCCEEDED)
        assertThat(
            registry.find(WorkflowLivenessMetrics.EXPECTED_INTERVAL_SECONDS)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "lending-provisioning-cycle")
                .gauge()?.value(),
        ).isEqualTo(Duration.ofHours(24).toSeconds().toDouble())

        scheduler.runProvisioningPass().await().indefinitely()

        assertThat(ageOf(registry, "lending-provisioning-cycle")!!)
            .describedAs("the job ran but recorded no success")
            .isLessThan(TOLERANCE_SECONDS)
        assertThat(successRecordedOf(registry, "lending-provisioning-cycle")).isEqualTo(1.0)
    }

    @Test
    fun `a provisioning pass with uncovered loans records no success`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        val cycleUseCase = object : RunProvisioningCycleUseCase {
            override fun runProvisioningCycle(period: String, asOf: LocalDate, limit: Int) = Uni.createFrom().item(
                ProvisioningRunOutcome(period, loansAssessed = 500, journalsQueued = 20),
            )
        }
        val coverage = mockk<com.openbank.lending.application.port.out.ProvisioningCoverageRepository> {
            every { countEligibleForProvisioning() } returns Uni.createFrom().item(501L)
            every { countForPeriod(any()) } returns Uni.createFrom().item(500L)
            every { countUnprovisioned(any()) } returns Uni.createFrom().item(1L)
        }
        val scheduler = ProvisioningCycleScheduler(
            cycleUseCase,
            500,
            clock,
            metricsOver(registry),
            coverage,
            cycleRuns(),
            null,
            RecordingCloseJobRuns(),
        )
        scheduler.onStart(StartupEvent())

        scheduler.runProvisioningPass().await().indefinitely()

        assertThat(successRecordedOf(registry, "lending-provisioning-cycle"))
            .describedAs("an incomplete reporting period must not count as a successful workflow")
            .isEqualTo(NOT_YET_SUCCEEDED)
    }

    @Test
    fun `an unreadable provisioning coverage cannot certify success`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        val cycleUseCase = object : RunProvisioningCycleUseCase {
            override fun runProvisioningCycle(period: String, asOf: LocalDate, limit: Int) =
                Uni.createFrom().item(ProvisioningRunOutcome(period, loansAssessed = 500, journalsQueued = 20))
        }
        val coverage = mockk<com.openbank.lending.application.port.out.ProvisioningCoverageRepository> {
            every { countEligibleForProvisioning() } returns Uni.createFrom().item(500L)
            every { countForPeriod(any()) } returns Uni.createFrom().item(500L)
            every { countUnprovisioned(any()) } returns
                Uni.createFrom().failure(IllegalStateException("read unavailable"))
        }
        val scheduler = ProvisioningCycleScheduler(
            cycleUseCase,
            500,
            clock,
            metricsOver(registry),
            coverage,
            cycleRuns(),
            null,
            RecordingCloseJobRuns(),
        )
        scheduler.onStart(StartupEvent())

        scheduler.runProvisioningPass().await().indefinitely()

        assertThat(successRecordedOf(registry, "lending-provisioning-cycle"))
            .describedAs("an unknown coverage result must not count as a successful workflow")
            .isEqualTo(NOT_YET_SUCCEEDED)
    }

    @Test
    fun `a completed current day cannot hide an interrupted earlier day`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-06-16T04:00:00Z"), ZoneOffset.UTC)
        val cycle = mockk<RunProvisioningCycleUseCase> {
            every { runProvisioningCycle(any(), any(), any(), any()) } returns
                Uni.createFrom().item(ProvisioningRunOutcome("2026-06-16", 2, 1))
        }
        val coverage = mockk<com.openbank.lending.application.port.out.ProvisioningCoverageRepository> {
            every { countEligibleForProvisioning() } returns Uni.createFrom().item(2L)
            every { countForPeriod(any()) } returns Uni.createFrom().item(2L)
            every { countUnprovisioned(any()) } returns Uni.createFrom().item(0L)
        }
        val scheduler = ProvisioningCycleScheduler(
            cycle,
            500,
            clock,
            metricsOver(registry),
            coverage,
            cycleRuns(unresolvedPriorDays = 1),
            registry,
            RecordingCloseJobRuns(),
        )
        scheduler.onStart(StartupEvent())

        scheduler.runProvisioningPass().await().indefinitely()

        assertThat(successRecordedOf(registry, "lending-provisioning-cycle")).isEqualTo(NOT_YET_SUCCEEDED)
        assertThat(registry.get("openbank.lending.provisioning.unresolved.prior.days").gauge().value())
            .isEqualTo(1.0)
    }

    @Test
    fun `a failed provisioning cycle records no success`() {
        val registry = SimpleMeterRegistry()
        val clock = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        val cycleUseCase = object : RunProvisioningCycleUseCase {
            override fun runProvisioningCycle(
                period: String,
                asOf: LocalDate,
                limit: Int,
            ): Uni<ProvisioningRunOutcome> = Uni.createFrom().failure(IllegalStateException("db unavailable"))
        }
        val scheduler =
            ProvisioningCycleScheduler(
                cycleUseCase,
                batchSize = 500,
                clock = clock,
                domainMetrics = metricsOver(registry),
                // Stubbed, not relaxed: a relaxed mockk answers a Uni-returning method with a mocked
                // Uni that never emits, so the coverage read after the drain hung the test forever
                // (CI cancelled the lending build at 45 min).
                coverage =
                mockk(relaxed = true) {
                    every { countEligibleForProvisioning() } returns Uni.createFrom().item(5L)
                    every { countUnprovisioned(any()) } returns Uni.createFrom().item(0L)
                    every { countForPeriod(any()) } returns Uni.createFrom().item(5L)
                },
                runs = cycleRuns(),
                registry = null,
                closeJobRuns = RecordingCloseJobRuns(),
            )
        scheduler.onStart(StartupEvent())

        runCatching { scheduler.runProvisioningPass().await().indefinitely() }

        assertThat(successRecordedOf(registry, "lending-provisioning-cycle"))
            .describedAs("a failed run must not record a success")
            .isEqualTo(NOT_YET_SUCCEEDED)
    }

    @Test
    fun `FOS recovery continues after a signature failure and counts one degraded run`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val signature = mockk<SignatureIntent> {
            every { id } returns UUID.randomUUID()
            every { synthetic } returns false
        }
        val operation = mockk<FosOperation> {
            every { command } returns FosCommand(actor = "test", synthetic = false)
        }
        val intents = mockk<SignatureIntents> {
            every { claimDue(any()) } returns Uni.createFrom().item(listOf(signature))
        }
        val fos = mockk<FosLoanOperations> {
            every { claimDue(any()) } returns Uni.createFrom().item(listOf(operation))
        }
        val lending = mockk<LendingService> {
            every { finishSignatureIntent(signature) } returns
                Uni.createFrom().failure(IllegalStateException("signature unavailable"))
            every { resumeFosOperation(operation) } returns Uni.createFrom().item(Unit)
        }
        val scheduler = SignatureRecoveryScheduler(intents, fos, lending, metricsOver(registry))

        scheduler.recover()

        verifyOrder {
            lending.finishSignatureIntent(signature)
            lending.resumeFosOperation(operation)
        }
        val outcomes = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "lending-signature-recovery")
            .counters()
        assertThat(outcomes.sumOf { it.count() }).isEqualTo(1.0)
        assertThat(outcomes.single { it.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG) == "degraded" }.count())
            .isEqualTo(1.0)
        assertThat(successRecordedOf(registry, "lending-signature-recovery")).isEqualTo(NOT_YET_SUCCEEDED)
    }

    private companion object {
        const val TOLERANCE_SECONDS = 5.0

        // A workflow registered moments ago is seconds old. This ceiling sits far below the
        // tightest real threshold in the fleet (2x an hourly interval) and astronomically below
        // the ~1.8e9 the EPOCH seed produced, so it fails loudly if the seed ever regresses.
        val BOOT_SEED_CEILING_SECONDS = Duration.ofHours(1).toSeconds().toDouble()
        const val NOT_YET_SUCCEEDED = 0.0
    }
}
