// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.

package com.openbank.flakytest.infrastructure.audit

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessMetrics
import com.openbank.libs.persistence.outbox.OutboxStatus
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.smallrye.reactive.messaging.kafka.Record
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture

class FlakyTestAuditOutboxHeartbeatTest {
    private val outbox = mockk<FlakyTestAuditOutbox>()
    private val emitterInstance = mockk<Instance<Emitter<Record<String, String>>>>()
    private val registry = SimpleMeterRegistry()

    private fun dispatcher(enabled: Boolean): FlakyTestAuditOutboxDispatcher {
        val instance = mockk<Instance<MeterRegistry>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns registry
        return FlakyTestAuditOutboxDispatcher(outbox, emitterInstance, enabled, Duration.ofSeconds(5)).also {
            it.metrics = DomainMetrics().apply { registryInstance = instance }
            it.registerHeartbeat()
        }
    }

    private fun successRecorded(): Double? = registry
        .find(WorkflowLivenessMetrics.SUCCESS_RECORDED)
        .tag(WorkflowLivenessMetrics.WORKFLOW_TAG, "flaky-test-hunter-audit-outbox-dispatch")
        .gauge()
        ?.value()

    @Test
    fun `an empty poll records the heartbeat`(): Unit = runBlocking {
        coEvery { outbox.claim(25) } returns emptyList()
        val dispatcher = dispatcher(enabled = true)
        assertThat(successRecorded()).isEqualTo(0.0)

        dispatcher.dispatch()

        assertThat(successRecorded()).isEqualTo(1.0)
    }

    @Test
    fun `a rejected send does not record a successful poll`(): Unit = runBlocking {
        val emitter = mockk<Emitter<Record<String, String>>>()
        coEvery { outbox.claim(25) } returns listOf(FlakyTestAuditOutbox.Claimed(UUID.randomUUID(), "{}"))
        every { emitterInstance.get() } returns emitter
        every { emitter.send(any()) } returns CompletableFuture.failedFuture(IllegalStateException("broker down"))
        coEvery { outbox.failed(any(), any()) } returns OutboxStatus.FAILED
        val dispatcher = dispatcher(enabled = true)

        dispatcher.dispatch()

        assertThat(successRecorded()).isEqualTo(0.0)
    }

    @Test
    fun `a disabled dispatcher registers no heartbeat`(): Unit = runBlocking {
        val dispatcher = dispatcher(enabled = false)

        dispatcher.dispatch()

        assertThat(successRecorded()).isNull()
    }
}
