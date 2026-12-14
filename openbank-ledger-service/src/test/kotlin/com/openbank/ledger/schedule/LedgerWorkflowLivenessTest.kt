// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.schedule

import com.openbank.ledger.application.port.`in`.FxRevaluationResult
import com.openbank.ledger.application.port.`in`.FxRevaluationRun
import com.openbank.ledger.application.port.`in`.FxRevaluationUseCase
import com.openbank.ledger.application.port.`in`.RevalueFxCommand
import com.openbank.ledger.infrastructure.schedule.FxRevaluationScheduler
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.persistence.lock.ClusterLock
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDate

/**
 * ADR-0160 mechanism 3 liveness for the ledger's money-path schedulers (#2239).
 *
 * These jobs had NO runtime liveness signal. `SubledgerTieOutBreak` is an `increase()` rule, so a
 * job that never runs produces no increase and the rule stays silent — it alerts on the control
 * finding a break, never on the control being absent. FX revaluation had no metric, no watchdog and
 * no rule at all.
 *
 * The test drives the SCHEDULER, not `DomainMetrics`: asserting the library method works would pass
 * against a scheduler that never calls it, which is the whole defect. It pins both halves — the
 * gauge is registered at startup under the scheduler's own workflow tag, AND the age collapses when
 * the job succeeds. A gauge registered but never recorded still alerts once its own grace elapses,
 * which is a different bug wearing the same green — `openbank.workflow.success.recorded` is what
 * separates the two for triage.
 */
class LedgerWorkflowLivenessTest {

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

    /** Runs the block inline, as a pod that wins the advisory lock does. */
    private fun winningLock(): ClusterLock = object : ClusterLock {
        override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? = block()
    }

    private fun scheduler(metrics: DomainMetrics, useCase: FxRevaluationUseCase) =
        FxRevaluationScheduler(useCase, winningLock(), metrics)

    @Test
    fun `fx revaluation registers a liveness gauge at startup and collapses its age on a successful run`(): Unit =
        runBlocking {
            val registry = SimpleMeterRegistry()
            val useCase = outcomeUseCase(newlyPosted = true, missingFixings = 0)
            val job = scheduler(metricsOver(registry), useCase)

            job.onStart(StartupEvent())

            // Registered, seeded at registration — seconds of age, not the decades Instant.EPOCH
            // used to produce — and flagged as not having succeeded yet.
            val neverRan = ageOf(registry, WORKFLOW)
            assertThat(neverRan).describedAs("liveness gauge was not registered at startup").isNotNull()
            assertThat(neverRan!!)
                .describedAs("the age gauge must be seeded at registration, not at Instant.EPOCH")
                .isLessThan(BOOT_SEED_CEILING_SECONDS)
            assertThat(successRecordedOf(registry, WORKFLOW)).isEqualTo(NOT_YET_SUCCEEDED)

            // The expected-interval gauge is the other half of the generic rule's expression;
            // without it the age has no threshold to be compared against.
            assertThat(
                registry.find(WorkflowLivenessMetrics.EXPECTED_INTERVAL_SECONDS)
                    .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW)
                    .gauge()?.value(),
            ).isEqualTo(Duration.ofDays(1).toSeconds().toDouble())

            job.revalueDaily()

            assertThat(ageOf(registry, WORKFLOW)!!)
                .describedAs("the job ran but recorded no success")
                .isLessThan(TOLERANCE_SECONDS)
        }

    @Test
    fun `a failed run records no success, so the gauge keeps ageing`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val useCase = object : FxRevaluationUseCase {
            override suspend fun revalueWithOutcome(command: RevalueFxCommand): FxRevaluationRun =
                error("revaluation blew up on ${LocalDate.now()}")
        }
        val job = scheduler(metricsOver(registry), useCase)
        job.onStart(StartupEvent())

        // The scheduler swallows the failure by design (it must never crash) — the point of the
        // assertion is that swallowing it must not look like a success.
        job.revalueDaily()

        assertThat(successRecordedOf(registry, WORKFLOW))
            .describedAs("a failed run must not record a success")
            .isEqualTo(NOT_YET_SUCCEEDED)
    }

    @Test
    fun `a newly posted journal with a missing required fixing degrades the run`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val job = scheduler(metricsOver(registry), outcomeUseCase(newlyPosted = true, missingFixings = 1))
        job.onStart(StartupEvent())

        job.revalueDaily()

        assertThat(outcomeCount(registry, "degraded")).isEqualTo(1.0)
        assertThat(successRecordedOf(registry, WORKFLOW)).isEqualTo(NOT_YET_SUCCEEDED)
    }

    @Test
    fun `an existing journal without missing fixings is a healthy no-op`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val job = scheduler(metricsOver(registry), outcomeUseCase(newlyPosted = false, missingFixings = 0))
        job.onStart(StartupEvent())

        job.revalueDaily()

        assertThat(outcomeCount(registry, "nothing_to_do")).isEqualTo(1.0)
    }

    @Test
    fun `a successful posting is not counted if the lock transaction fails`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val failure = IllegalStateException("lock transaction failed")
        val lock = object : ClusterLock {
            override suspend fun <T> tryRunExclusively(jobName: String, block: suspend () -> T): T? {
                block()
                assertThat(outcomeCount(registry, "succeeded")).isZero()
                throw failure
            }
        }
        val job = FxRevaluationScheduler(
            outcomeUseCase(newlyPosted = true, missingFixings = 0),
            lock,
            metricsOver(registry),
        )
        job.onStart(StartupEvent())

        assertThat(runCatching { job.revalueDaily() }.exceptionOrNull()).isSameAs(failure)

        assertThat(outcomeCount(registry, "failed")).isEqualTo(1.0)
        assertThat(successRecordedOf(registry, WORKFLOW)).isEqualTo(NOT_YET_SUCCEEDED)
    }

    private fun outcomeUseCase(newlyPosted: Boolean, missingFixings: Int) = object : FxRevaluationUseCase {
        override suspend fun revalue(command: RevalueFxCommand) = revalueWithOutcome(command).result
        override suspend fun revalueWithOutcome(command: RevalueFxCommand) =
            FxRevaluationRun(
                FxRevaluationResult(command.date, posted = true, journalId = null, movements = emptyMap()),
                newlyPosted,
                missingFixings,
            )
    }

    private fun outcomeCount(registry: MeterRegistry, outcome: String) = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, WORKFLOW)
        .tag(WorkflowLivenessMetrics.OUTCOME_TAG, outcome)
        .counter()?.count() ?: 0.0

    private companion object {
        const val WORKFLOW = "ledger-fx-revaluation"
        const val TOLERANCE_SECONDS = 5.0

        // A workflow registered moments ago is seconds old. This ceiling sits far below the
        // tightest real threshold in the fleet (2x an hourly interval) and astronomically below
        // the ~1.8e9 the EPOCH seed produced, so it fails loudly if the seed ever regresses.
        val BOOT_SEED_CEILING_SECONDS = Duration.ofHours(1).toSeconds().toDouble()
        const val NOT_YET_SUCCEEDED = 0.0
    }
}
