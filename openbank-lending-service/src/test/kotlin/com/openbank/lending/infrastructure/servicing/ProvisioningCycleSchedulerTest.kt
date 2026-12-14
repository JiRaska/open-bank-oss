// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.servicing

import com.openbank.lending.application.port.`in`.RunProvisioningCycleUseCase
import com.openbank.lending.application.port.out.ProvisioningCycleRunRepository
import com.openbank.lending.domain.model.ProvisioningRunOutcome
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
import kotlinx.coroutines.CancellationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.function.Supplier

/**
 * The IFRS 9 provisioning posting loop must run the cycle for the clock's current calendar month with
 * the configured batch size, warn when the batch may have truncated the active loan book, and let a
 * cycle failure surface (mirrors [InterestAccrualSchedulerTest]).
 */
class ProvisioningCycleSchedulerTest {

    private val cycle = mockk<RunProvisioningCycleUseCase>()
    private val clock = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
    private val runs = mockk<ProvisioningCycleRunRepository> {
        every { markStarted(any(), any()) } returns Uni.createFrom().item(UUID.randomUUID())
        every { markResult(any(), any(), any(), any()) } returns Uni.createFrom().item(Unit)
        every { countUnresolvedBefore(any()) } returns Uni.createFrom().item(0L)
    }
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics>()
    private val coverage = mockk<com.openbank.lending.application.port.out.ProvisioningCoverageRepository> {
        every { countEligibleForProvisioning() } returns Uni.createFrom().item(0L)
        every { countUnprovisioned(any()) } returns Uni.createFrom().item(0L)
        every { countForPeriod(any()) } returns Uni.createFrom().item(0L)
    }
    private val scheduler = ProvisioningCycleScheduler(
        cycle,
        batchSize = 500,
        clock = clock,
        domainMetrics = metrics,
        coverage = coverage,
        runs = runs,
        registry = null,
        closeJobRuns = RecordingCloseJobRuns(),
    )

    @BeforeEach
    fun stubPanacheSession() {
        every { metrics.registerWorkflowLiveness("lending-provisioning-cycle", any()) } returns recorder
        scheduler.onStart(StartupEvent())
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
    fun `runs the cycle for the clock's current period with the configured batch size`() {
        every { cycle.runProvisioningCycle("2026-06-15", any(), 500, any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome(period = "2026-06-15", loansAssessed = 3, journalsQueued = 1))

        val result = scheduler.runProvisioningPass().await().indefinitely()

        assertThat(result).isNull()
        verify(exactly = 1) { cycle.runProvisioningCycle("2026-06-15", any(), 500, any()) }
    }

    @Test
    fun `completes quietly when the assessed count is below the batch size`() {
        every { cycle.runProvisioningCycle("2026-06-15", any(), 500, any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome(period = "2026-06-15", loansAssessed = 3, journalsQueued = 0))

        scheduler.runProvisioningPass().await().indefinitely()

        verify(exactly = 1) { cycle.runProvisioningCycle("2026-06-15", any(), 500, any()) }
    }

    @Test
    fun `a failing cycle propagates so the scheduler tick is marked failed`() {
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("ledger down"))

        assertThatThrownBy { scheduler.runProvisioningPass().await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("ledger down")
        verify(exactly = 1) { recorder.recordRun(succeeded = 0, failedByReason = mapOf("cycle_failed" to 1)) }
    }

    @Test
    fun `an aborted cycle reports its confirmed prefix without certifying the day`() {
        val failure = IllegalStateException("later assessment failed")
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } answers {
            val onAssessed = arg<(Int) -> Unit>(3)
            Uni.createFrom().deferred {
                onAssessed(1)
                Uni.createFrom().failure<ProvisioningRunOutcome>(failure)
            }
        }

        assertThat(runCatching { scheduler.runProvisioningPass().await().indefinitely() }.exceptionOrNull())
            .isSameAs(failure)

        verify(exactly = 1) { recorder.recordRun(succeeded = 1, failedByReason = mapOf("cycle_failed" to 1)) }
        verify(exactly = 0) { runs.markResult(any(), any(), any(), any()) }
    }

    @Test
    fun `missing coverage and earlier unresolved days degrade an assessed pass`() {
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome("2026-06-15", 2, 1))
        every { coverage.countUnprovisioned(any()) } returns Uni.createFrom().item(3L)
        every { runs.countUnresolvedBefore(any()) } returns Uni.createFrom().item(1L)

        scheduler.runProvisioningPass().await().indefinitely()

        verify(exactly = 1) {
            recorder.recordRun(
                succeeded = 2,
                failedByReason = mapOf("coverage_unavailable" to 0, "unprovisioned" to 3, "prior_day_unresolved" to 1),
            )
        }
    }

    @Test
    fun `a coverage failure is distinct from full coverage`() {
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome("2026-06-15", 2, 1))
        every { coverage.countUnprovisioned(any()) } returns
            Uni.createFrom().failure(IllegalStateException("coverage unavailable"))

        scheduler.runProvisioningPass().await().indefinitely()

        verify(exactly = 1) {
            recorder.recordRun(
                succeeded = 2,
                failedByReason = mapOf("coverage_unavailable" to 1, "unprovisioned" to 0, "prior_day_unresolved" to 0),
            )
        }
    }

    @Test
    fun `a failed evidence write keeps the completed cycle's assessment count`() {
        val failure = IllegalStateException("result not persisted")
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome("2026-06-15", 2, 1))
        every { runs.markResult(any(), any(), any(), any()) } returns Uni.createFrom().failure(failure)

        assertThat(runCatching { scheduler.runProvisioningPass().await().indefinitely() }.exceptionOrNull())
            .isSameAs(failure)

        verify(exactly = 1) { recorder.recordRun(succeeded = 2, failedByReason = mapOf("cycle_failed" to 1)) }
    }

    @Test
    fun `cancellation exits without recording an outcome`() {
        val cancelled = CancellationException("run cancelled")
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome("2026-06-15", 2, 1))
        every { coverage.countUnprovisioned(any()) } returns Uni.createFrom().failure(cancelled)

        assertThat(runCatching { scheduler.runProvisioningPass().await().indefinitely() }.exceptionOrNull())
            .isSameAs(cancelled)

        verify { recorder wasNot Called }
    }

    @Test
    fun `an earlier gap remains observable when the current cycle also fails`() {
        every { runs.countUnresolvedBefore(any()) } returns Uni.createFrom().item(1L)
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("current pass failed"))
        val registry = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
        val observed = ProvisioningCycleScheduler(
            cycle,
            500,
            clock,
            mockk(relaxed = true),
            mockk(relaxed = true),
            runs,
            registry,
            RecordingCloseJobRuns(),
        )
        observed.onStart(io.quarkus.runtime.StartupEvent())

        assertThatThrownBy { observed.runProvisioningPass().await().indefinitely() }
            .hasMessageContaining("current pass failed")
        assertThat(registry.get("openbank.lending.provisioning.unresolved.prior.days").gauge().value())
            .isEqualTo(1.0)
        registry.close()
    }

    @Test
    fun `a closed loan provision cannot hide an active loan missing provision`() {
        // Two different loans: one closed with a period row, one active without one.
        // The two totals are both 1, but the uncovered ACTIVE population is also 1.
        val registry = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
        val coverageLoans = mockk<com.openbank.lending.application.port.out.ProvisioningCoverageRepository> {
            every { countEligibleForProvisioning() } returns Uni.createFrom().item(1L)
            every { countUnprovisioned("2026-06-15") } returns Uni.createFrom().item(1L)
            every { countForPeriod("2026-06-15") } returns Uni.createFrom().item(1L)
        }
        val observed = ProvisioningCycleScheduler(
            cycle,
            batchSize = 500,
            clock = clock,
            domainMetrics = mockk(relaxed = true),
            coverage = coverageLoans,
            runs = runs,
            registry = registry,
            closeJobRuns = RecordingCloseJobRuns(),
        )
        observed.onStart(io.quarkus.runtime.StartupEvent())
        every { cycle.runProvisioningCycle("2026-06-15", any(), 500, any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome("2026-06-15", 500, 0))

        observed.runProvisioningPass().await().indefinitely()

        assertThat(registry.get("openbank.lending.provisioning.unprovisioned").gauge().value()).isEqualTo(1.0)
        registry.close()
    }

    // Review fix: the loans-assessed count travels with the pass's own outcome, never a bean field
    // that the previous pass left behind.
    @Test
    fun `each pass records its own loans-assessed count, and a failed pass records none`() {
        val evidence = RecordingCloseJobRuns()
        val observed = ProvisioningCycleScheduler(
            cycle,
            batchSize = 500,
            clock = clock,
            domainMetrics = mockk(relaxed = true),
            coverage = mockk {
                every { countEligibleForProvisioning() } returns Uni.createFrom().item(0L)
                every { countUnprovisioned(any()) } returns Uni.createFrom().item(0L)
                every { countForPeriod(any()) } returns Uni.createFrom().item(0L)
            },
            runs = runs,
            registry = null,
            closeJobRuns = evidence,
        )
        val day = java.time.LocalDate.of(2026, 6, 15)
        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().item(ProvisioningRunOutcome("2026-06-15", 5, 0))
        observed.runProvisioningPass().await().indefinitely()
        assertThat(evidence.runs.getValue(day to LendingCloseJobs.PROVISIONING).itemsProcessed).isEqualTo(5)

        every { cycle.runProvisioningCycle(any(), any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("ledger down"))
        runCatching { observed.runProvisioningPass().await().indefinitely() }

        val afterFailure = evidence.runs.getValue(day to LendingCloseJobs.PROVISIONING)
        assertThat(afterFailure.itemsProcessed).describedAs("the failed pass adds nothing").isEqualTo(5)
        assertThat(afterFailure.refusalReason).isEqualTo(LendingCloseJobs.REASON_PROVISIONING_FAILED)
        assertThat(evidence.inFlight).isEmpty()
    }
}
