// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.treasury.application.usecase.FixingRunResult
import com.openbank.treasury.application.usecase.FixingService
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class FixingSchedulerTest {
    private val fixings = mockk<FixingService>()
    private val registry = SimpleMeterRegistry()
    private val date = LocalDate.of(2026, 12, 14)
    private val metrics = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
            every { instance.isResolvable } returns true
            every { instance.get() } returns registry
        }
    }

    private val scheduler = FixingScheduler(
        fixings,
        metrics,
        registry,
        Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC),
        enabled = true,
    ).also { it.registerLiveness(mockk()) }

    @Test
    fun `a quality block with no fixed flows records a failed run`(): Unit = runBlocking {
        coEvery { fixings.runWithProgress(date, any()) } returns
            FixingRunResult(date, 0, emptyList(), listOf(mockk(relaxed = true)), emptyList())

        scheduler.run()

        assertThat(outcomeCount("failed")).isEqualTo(1.0)
        assertThat(outcomeCount("succeeded")).isZero()
    }

    @Test
    fun `a fixed flow and a failed index record a degraded run`(): Unit = runBlocking {
        coEvery { fixings.runWithProgress(date, any()) } coAnswers {
            secondArg<(Int) -> Unit>()(1)
            FixingRunResult(date, 0, emptyList(), emptyList(), listOf(IllegalStateException("same index failed later")))
        }

        scheduler.run()

        assertThat(outcomeCount("degraded")).isEqualTo(1.0)
    }

    @Test
    fun `fixed flows still count when recording day completion fails`(): Unit = runBlocking {
        coEvery { fixings.runWithProgress(date, any()) } coAnswers {
            secondArg<(Int) -> Unit>()(1)
            throw IllegalStateException("completion record failed")
        }

        scheduler.run()

        assertThat(outcomeCount("degraded")).isEqualTo(1.0)
    }

    private fun outcomeCount(outcome: String) = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-fixing-run")
        .tag(WorkflowLivenessMetrics.OUTCOME_TAG, outcome)
        .counter()?.count() ?: 0.0
}
