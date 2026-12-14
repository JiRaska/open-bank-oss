// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.scheduler

import com.openbank.account.application.usecase.ProtectedAccountService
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
import java.util.UUID

class ProtectedAccountDeadlineSweepTest {

    @Test
    fun `a failed escalation leaves the batch degraded even when a later escalation succeeds`(): Unit = runBlocking {
        val failed = UUID.randomUUID()
        val escalated = UUID.randomUUID()
        val service = mockk<ProtectedAccountService>()
        coEvery { service.overdueIds(any()) } returns listOf(failed, escalated)
        coEvery { service.escalateIfOverdue(failed) } throws IllegalStateException("escalation failed")
        coEvery { service.escalateIfOverdue(escalated) } returns true
        val registry = SimpleMeterRegistry()
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        val metrics = DomainMetrics().apply { registryInstance = instance }
        val sweep = ProtectedAccountDeadlineSweep(service, metrics, registry)
        sweep.registerLiveness(StartupEvent())

        sweep.sweep()

        val workflow = "account-protected-account-deadline"
        val outcome = registry.find(WorkflowLivenessMetrics.OUTCOMES)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
            .counters()
            .single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo("degraded")
        assertThat(outcome.count()).isEqualTo(1.0)
        val successRecorded = registry.get(WorkflowLivenessMetrics.SUCCESS_RECORDED)
            .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, workflow)
            .gauge()
        assertThat(successRecorded.value()).isZero()
    }
}
