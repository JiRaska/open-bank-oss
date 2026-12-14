// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.treasury.application.port.out.LedgerReadPort
import com.openbank.treasury.application.port.out.NostroGl
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class FundingMonitorSchedulerTest {

    @Test
    fun `one readable balance and one missing balance produce a degraded observation`(): Unit = runBlocking {
        val registry = SimpleMeterRegistry()
        val metrics = DomainMetrics().apply {
            registryInstance = mockk<Instance<MeterRegistry>>().also { instance ->
                every { instance.isResolvable } returns true
                every { instance.get() } returns registry
            }
        }
        val ledger = mockk<LedgerReadPort>()
        coEvery { ledger.nostroAccounts() } returns mapOf(
            "CZK" to NostroGl("1001", UUID.randomUUID()),
            "EUR" to NostroGl("1002", UUID.randomUUID()),
        )
        coEvery { ledger.accountBalance("1001", "CZK", any()) } returns BigDecimal.ZERO
        coEvery { ledger.accountBalance("1002", "EUR", any()) } returns null
        val clock = Clock.fixed(Instant.parse("2026-12-14T10:00:00Z"), ZoneOffset.UTC)
        val scheduler = FundingMonitorScheduler(ledger, metrics, registry, clock, enabled = true)
        scheduler.register(mockk())

        scheduler.run()

        assertThat(
            registry.find(WorkflowLivenessMetrics.OUTCOMES)
                .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "treasury-funding-monitor")
                .tag(WorkflowLivenessMetrics.OUTCOME_TAG, "degraded")
                .counter()?.count(),
        ).isEqualTo(1.0)
        val gauge = "openbank.treasury.funding.contra_balance"
        assertThat(registry.get(gauge).tag("currency", "CZK").gauge().value()).isZero()
        assertThat(registry.get(gauge).tag("currency", "EUR").gauge().value()).isNaN()
    }
}
