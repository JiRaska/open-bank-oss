// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.observability

import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.quarkus.scheduler.Scheduled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import kotlin.coroutines.Continuation

class AccountRestrictionBarrierObservabilityTest {
    private val registry = SimpleMeterRegistry()
    private val recorder = mock(WorkflowLivenessRecorder::class.java)

    @Test
    fun `gauge distinguishes active empty and unmeasured durable evidence`(): Unit = runBlocking {
        val store = mock(AccountRestrictionFailureStore::class.java)
        `when`(store.hasFailures()).thenReturn(true, false)
        val gauge = gauge(store)

        assertThat(gauge.current()).isEqualTo(-1)
        assertThat(metricValue()).isEqualTo(-1.0)

        gauge.refresh()
        assertThat(metricValue()).isEqualTo(1.0)

        gauge.refresh()
        assertThat(metricValue()).isEqualTo(0.0)
    }

    @Test
    fun `read failure invalidates a previous healthy measurement`(): Unit = runBlocking {
        val store = mock(AccountRestrictionFailureStore::class.java)
        `when`(store.hasFailures()).thenReturn(false).thenThrow(StoreUnavailable())
        val gauge = gauge(store)

        gauge.refresh()
        assertThat(metricValue()).isEqualTo(0.0)

        gauge.refresh()
        assertThat(metricValue()).isEqualTo(-1.0)
        verify(recorder).recordRun(WorkflowOutcome.Succeeded(1))
        verify(recorder).recordRun(WorkflowOutcome.Failed)
    }

    @Test
    fun `cancellation invalidates evidence and propagates`(): Unit = runBlocking {
        val store = mock(AccountRestrictionFailureStore::class.java)
        `when`(store.hasFailures()).thenReturn(false).thenThrow(CancellationException("stop"))
        val gauge = gauge(store)
        gauge.refresh()

        assertThat(runCatching { gauge.refresh() }.exceptionOrNull())
            .isInstanceOf(CancellationException::class.java)
        assertThat(metricValue()).isEqualTo(-1.0)
    }

    @Test
    fun `scheduler is suspending and does not use a blocking bridge`() {
        val refresh = AccountRestrictionBarrierObservability::class.java.declaredMethods.single { it.name == "refresh" }
        val scheduled = refresh.getAnnotation(Scheduled::class.java)

        assertThat(refresh.parameterTypes).containsExactly(Continuation::class.java)
        assertThat(scheduled).isNotNull
        assertThat(scheduled.identity).isEqualTo("account-restriction-barrier-gauge")
    }

    private fun gauge(store: AccountRestrictionFailureStore): AccountRestrictionBarrierObservability {
        val domainMetrics = mock(DomainMetrics::class.java)
        `when`(
            domainMetrics.registerWorkflowLiveness(
                AccountRestrictionBarrierObservability.WORKFLOW_NAME,
                AccountRestrictionBarrierObservability.EXPECTED_INTERVAL,
            ),
        ).thenReturn(recorder)
        return AccountRestrictionBarrierObservability(store, registry, domainMetrics).also { it.register() }
    }

    private fun metricValue(): Double =
        registry.get(AccountRestrictionBarrierObservability.BARRIER_METRIC).gauge().value()

    private class StoreUnavailable : RuntimeException()
}
