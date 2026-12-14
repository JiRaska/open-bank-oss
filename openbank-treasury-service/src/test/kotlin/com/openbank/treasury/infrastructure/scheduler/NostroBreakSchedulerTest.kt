// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.treasury.application.port.`in`.NostroBreakSweep
import com.openbank.treasury.application.port.`in`.NostroBreakUseCase
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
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

class NostroBreakSchedulerTest {

    private val breaks = mockk<NostroBreakUseCase>()

    private fun sweepsThrough(at: String, expected: String): Unit = runBlocking {
        coEvery { breaks.sweepWithProgress(any(), any()) } returns NostroBreakSweep(0, emptyList(), 0, 0, 0)
        val clock = Clock.fixed(Instant.parse(at), ZoneOffset.UTC)
        NostroBreakScheduler(breaks, DomainMetrics(), SimpleMeterRegistry(), clock, true).run()
        coVerify(exactly = 1) { breaks.sweepWithProgress(LocalDate.parse(expected), any()) }
    }

    @Test
    fun `after 22 00 UTC in summer the sweep runs for the Prague day`() {
        sweepsThrough("2026-07-15T22:30:00Z", "2026-07-16")
    }

    @Test
    fun `after 23 00 UTC in winter the sweep runs for the Prague day`() {
        sweepsThrough("2026-01-15T23:30:00Z", "2026-01-16")
    }

    @Test
    fun `one observed statement and one failed statement produce a degraded sweep`(): Unit = runBlocking {
        coEvery { breaks.sweepWithProgress(any(), any()) } coAnswers {
            secondArg<() -> Unit>()()
            NostroBreakSweep(
                observed = 2,
                failures = listOf(IllegalStateException("statement unavailable")),
                open = 0,
                aged = 0,
                alerted = 0,
            )
        }

        assertDegradedSweep()
    }

    @Test
    fun `completed work counts when an alert fails later in the sweep`(): Unit = runBlocking {
        coEvery { breaks.sweepWithProgress(any(), any()) } coAnswers {
            secondArg<() -> Unit>()()
            throw IllegalStateException("alert unavailable")
        }

        assertDegradedSweep()
    }

    private suspend fun assertDegradedSweep() {
        val registry = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
                every { instance.isResolvable } returns true
                every { instance.get() } returns registry
            }
        }
        val clock = Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC)
        val scheduler = NostroBreakScheduler(breaks, metrics, registry, clock, true).also { it.register(mockk()) }

        scheduler.run()

        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-nostro-break-sweep")
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "degraded")
                .counter()?.count(),
        ).isEqualTo(1.0)
    }
}
