// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.infrastructure.scheduler

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.sca.application.port.out.ScaDecisionEvidencePurge
import com.openbank.sca.application.usecase.DecisionEvidenceRetention
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.StartupEvent
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock

class DecisionEvidencePurgeSchedulerTest {
    private val registry = SimpleMeterRegistry()
    private val purge = mockk<ScaDecisionEvidencePurge>()
    private val domainMetrics = DomainMetrics().apply {
        registryInstance = mockk<Instance<MeterRegistry>>().also {
            every { it.isResolvable } returns true
            every { it.get() } returns registry
        }
    }

    @Test
    fun `a failed second batch keeps committed deletions without advancing liveness`(): Unit = runBlocking {
        coEvery { purge.purgeDecidedBefore(any(), 2) } returns 2 andThenThrows IllegalStateException("store down")

        scheduler().purge()

        assertOutcome("degraded")
        assertThat(purgedRows()).isEqualTo(2.0)
        assertThat(successRecorded()).isEqualTo(0.0)
    }

    @Test
    fun `an empty sweep records nothing to do and advances liveness`(): Unit = runBlocking {
        coEvery { purge.purgeDecidedBefore(any(), 2) } returns 0

        scheduler().purge()

        assertOutcome("nothing_to_do")
        assertThat(purgedRows()).isEqualTo(0.0)
        assertThat(successRecorded()).isEqualTo(1.0)
    }

    @Test
    fun `cancellation keeps committed deletions without recording a workflow outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("purge cancelled")
        coEvery { purge.purgeDecidedBefore(any(), 2) } returns 2 andThenThrows cancelled
        val scheduler = scheduler()

        val failure = runCatching { scheduler.purge() }.exceptionOrNull()

        assertThat(failure).isSameAs(cancelled)
        assertThat(purgedRows()).isEqualTo(2.0)
        assertThat(outcomes()).isEmpty()
    }

    private fun scheduler() = DecisionEvidencePurgeScheduler(
        DecisionEvidenceRetention(purge, Clock.systemUTC(), retentionDays = 1, batchSize = 2, maxBatchesPerRun = 3),
        domainMetrics,
        registry,
        enabled = true,
    ).apply { register(StartupEvent()) }

    private fun assertOutcome(expected: String) {
        val outcome = outcomes().single()
        assertThat(outcome.id.getTag(WorkflowLivenessMetrics.OUTCOME_TAG)).isEqualTo(expected)
        assertThat(outcome.count()).isEqualTo(1.0)
    }

    private fun outcomes() = registry.find(WorkflowLivenessMetrics.OUTCOMES)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "sca-decision-evidence-purge").counters()

    private fun successRecorded() = registry.find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "sca-decision-evidence-purge").gauge()?.value()

    private fun purgedRows() = registry.get("openbank.sca.decision.evidence.purged").counter().count()
}
