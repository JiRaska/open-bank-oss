// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing

import com.openbank.billing.application.usecase.AnnualFeeSummaryRunResult
import com.openbank.billing.application.usecase.AnnualFeeSummaryService
import com.openbank.billing.infrastructure.scheduler.AnnualFeeSummaryScheduler
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class AnnualFeeSummarySchedulerTest {
    @Test
    fun `a discovery failure after staging records degradation and propagates the same error`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        val service = mockk<AnnualFeeSummaryService>()
        val discoveryFailure = IllegalStateException("discovery unavailable")
        coEvery { service.publishForAllAccounts(2025, "CZK", 100) } returns AnnualFeeSummaryRunResult(
            published = 1,
            alreadyPublished = 0,
            missingParty = 0,
            failed = 0,
            discoveryFailure = discoveryFailure,
        )
        val scheduler = AnnualFeeSummaryScheduler(
            service,
            DomainMetrics().apply { registryInstance = instance },
            Clock.fixed(Instant.parse("2026-01-02T03:00:00Z"), ZoneOffset.UTC),
            enabled = true,
            currency = "CZK",
            discoveryPageSize = 100,
        )
        scheduler.registerLiveness(StartupEvent())

        val failure = runCatching { scheduler.runAnnualFeeSummary() }.exceptionOrNull()

        assertThat(failure).isSameAs(discoveryFailure)

        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "billing-annual-fee-summary")
            .counters().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(outcome.count()).isEqualTo(1.0)
        val success = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "billing-annual-fee-summary")
            .gauge()?.value()
        assertThat(success).isEqualTo(0.0)
    }
}
