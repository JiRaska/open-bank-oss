// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.scheduler

import com.openbank.interest.application.port.`in`.AccrualRunOutcome
import com.openbank.interest.application.port.`in`.AccrueInterestUseCase
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.InterestAccrual
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

class InterestMissingBalanceLivenessTest {
    @Test
    fun `two incomplete days count missing balances without adding successful runs`() {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        val metrics = DomainMetrics().apply { registryInstance = instance }
        val atBoot = InterestAccrualUnitMetrics(registry).balanceUnavailable
        assertThat(atBoot.count()).isZero()
        val clock = mockk<Clock>()
        var now = Instant.parse("2026-07-01T04:00:00Z")
        every { clock.instant() } answers { now }
        val dates = mutableListOf<LocalDate>()
        val useCase = object : AccrueInterestUseCase {
            override fun accrue(request: AccrualRequest): Uni<InterestAccrual> = error("unused")
            override fun accrueAll(date: LocalDate): Uni<Int> = error("unused")
            override fun accrueAllWithOutcome(date: LocalDate): Uni<AccrualRunOutcome> {
                dates.add(date)
                val outcome = if (dates.size == 1 || dates.size == 4) {
                    AccrualRunOutcome(10, 0, 0, null)
                } else {
                    AccrualRunOutcome(10, 0, 3, "balance unavailable")
                }
                return Uni.createFrom().item(outcome)
            }
        }
        val closeRuns = RecordingCloseJobRuns()
        val scheduler = InterestAccrualScheduler(useCase, clock, metrics, closeRuns)
        scheduler.onStart(StartupEvent())
        scheduler.runDailyAccrual().await().indefinitely()

        fun missing() = registry.find(WorkflowLivenessMetrics.UNITS)
            .tags(
                WorkflowLivenessMetrics.WORKFLOW_TAG,
                "interest-accrual",
                "outcome",
                "failed",
                "reason",
                "balance_unavailable",
            )
            .counter()?.count() ?: 0.0
        fun runs(outcome: String) = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tags(WorkflowLivenessMetrics.WORKFLOW_TAG, "interest-accrual", "outcome", outcome)
            .counter()?.count() ?: 0.0

        assertThat(runs("succeeded")).isEqualTo(1.0)
        assertThat(missing()).isZero()
        repeat(2) { day ->
            now = now.plusSeconds(SECONDS_PER_DAY)
            scheduler.runDailyAccrual().await().indefinitely()
            assertThat(runs("succeeded")).isEqualTo(1.0)
            assertThat(runs("degraded")).isEqualTo((day + 1).toDouble())
            assertThat(missing()).isEqualTo(((day + 1) * MISSING_PER_DAY).toDouble())
            assertThat(closeRuns.runs.getValue(dates.last() to InterestCloseJobs.ACCRUAL).refused)
                .isEqualTo(MISSING_PER_DAY)
        }
        now = now.plusSeconds(SECONDS_PER_DAY)
        scheduler.runDailyAccrual().await().indefinitely()
        assertThat(runs("succeeded")).isEqualTo(2.0)
        assertThat(missing()).isEqualTo((2 * MISSING_PER_DAY).toDouble())
        // The scheduler increments the series registered at boot, not a second one with other tags.
        assertThat(atBoot.count()).isEqualTo((2 * MISSING_PER_DAY).toDouble())
        assertThat(dates).containsExactly(
            LocalDate.parse("2026-07-01"),
            LocalDate.parse("2026-07-02"),
            LocalDate.parse("2026-07-03"),
            LocalDate.parse("2026-07-04"),
        )
    }

    private companion object {
        const val SECONDS_PER_DAY = 86_400L
        const val MISSING_PER_DAY = 3
    }
}
