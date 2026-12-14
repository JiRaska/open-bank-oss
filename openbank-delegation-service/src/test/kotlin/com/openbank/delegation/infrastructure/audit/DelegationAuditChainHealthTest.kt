// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.audit

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

class DelegationAuditChainHealthTest {
    private val registry = SimpleMeterRegistry()
    private val recorder = mockk<WorkflowLivenessRecorder>(relaxed = true)
    private val metrics = mockk<DomainMetrics> { every { registerWorkflowLiveness(any(), any()) } returns recorder }
    private val health = DelegationAuditChainHealth(registry, metrics).also { it.register() }

    @Test
    fun `a successful observation reports the chain state even if dead links exist`(): Unit = runBlocking {
        health.refreshWith { 2L to 27L }

        assertThat(registry.get(DelegationAuditChainHealth.METRIC).gauge().value()).isEqualTo(2.0)
        assertThat(registry.get(DelegationAuditChainHealth.HEAD_METRIC).gauge().value()).isEqualTo(27.0)
        verify(exactly = 1) { recorder.recordRun(succeeded = 1) }
    }

    @Test
    fun `a failed read reports failure and propagates`(): Unit = runBlocking {
        val failure = IllegalStateException("unavailable")

        assertThat(runCatching { health.refreshWith { throw failure } }.exceptionOrNull()).isSameAs(failure)

        verify(exactly = 1) { recorder.recordRun(WorkflowOutcome.Failed) }
    }

    @Test
    fun `cancellation propagates without reporting an outcome`(): Unit = runBlocking {
        val cancelled = CancellationException("stopped")

        assertThat(runCatching { health.refreshWith { throw cancelled } }.exceptionOrNull()).isSameAs(cancelled)

        verify { recorder wasNot Called }
    }
}
