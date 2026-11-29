// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.

package com.openbank.flakytest.infrastructure.audit

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.persistence.outbox.OutboxStatus
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.reactive.messaging.kafka.Record
import jakarta.enterprise.inject.Instance
import kotlinx.coroutines.runBlocking
import org.eclipse.microprofile.reactive.messaging.Emitter
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture

class DurableFlakyTestAuditPublisherTest {
    private val outbox = mockk<FlakyTestAuditOutbox>()

    @Test
    fun `publisher durably records the complete qualification payload before Kafka`(): Unit = runBlocking {
        val event = AuditEvent(
            actorId = "flaky-test-hunter",
            actorType = "AI_AGENT",
            operation = "agent.github.pr_open",
            resourceType = "flaky_test_finding",
            resourceId = "finding-1",
            payload = mapOf(
                "policy_decision" to "ALLOW",
                "pr_base_ref" to "qualification/flaky-test-hunter",
                "pr_url" to "https://example.invalid/pr/1",
            ),
        )
        coEvery { outbox.enqueue(any(), any()) } just Runs

        DurableFlakyTestAuditPublisher(outbox, jacksonObjectMapper().findAndRegisterModules()).publish(event)

        coVerify {
            outbox.enqueue(
                event.eventId,
                match {
                    it.contains("\"policy_decision\":\"ALLOW\"") &&
                        it.contains("\"pr_base_ref\":\"qualification/flaky-test-hunter\"") &&
                        it.contains("\"pr_url\":\"https://example.invalid/pr/1\"") &&
                        it.contains("\"sourceService\":\"flaky-test-hunter\"")
                },
            )
        }
    }

    @Test
    fun `publisher preserves a null aggregate instead of substituting the actor`(): Unit = runBlocking {
        val event = AuditEvent(
            actorId = "flaky-test-hunter",
            actorType = "AI_AGENT",
            operation = "agent.github.pr_open",
            resourceType = "flaky_test_finding",
            resourceId = null,
        )
        coEvery { outbox.enqueue(any(), any()) } just Runs

        DurableFlakyTestAuditPublisher(outbox, jacksonObjectMapper().findAndRegisterModules()).publish(event)

        coVerify {
            outbox.enqueue(
                event.eventId,
                match {
                    it.contains("\"aggregateId\":null") &&
                        !it.contains("\"aggregateId\":\"flaky-test-hunter\"")
                },
            )
        }
    }

    @Test
    fun `dispatcher retains the outbox row when Kafka rejects it`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val emitter = mockk<Emitter<Record<String, String>>>()
        val emitterInstance = mockk<Instance<Emitter<Record<String, String>>>>()
        coEvery { outbox.claim(25) } returns listOf(FlakyTestAuditOutbox.Claimed(id, "{}"))
        every { emitterInstance.get() } returns emitter
        every { emitter.send(any()) } returns
            CompletableFuture.failedFuture(IllegalStateException("broker unavailable"))
        coEvery { outbox.failed(any(), any()) } returns OutboxStatus.FAILED

        FlakyTestAuditOutboxDispatcher(outbox, emitterInstance, true, Duration.ofSeconds(5)).dispatch()

        coVerify { outbox.failed(id, match { it.contains("broker unavailable") }) }
        coVerify(exactly = 0) { outbox.published(any()) }
    }

    @Test
    fun `dispatcher propagates cancellation without failing the row or sending the next one`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        val emitter = mockk<Emitter<Record<String, String>>>()
        val emitterInstance = mockk<Instance<Emitter<Record<String, String>>>>()
        coEvery { outbox.claim(25) } returns listOf(
            FlakyTestAuditOutbox.Claimed(first, "{}"),
            FlakyTestAuditOutbox.Claimed(second, "{}"),
        )
        every { emitterInstance.get() } returns emitter
        every { emitter.send(any()) } returns
            CompletableFuture.failedFuture(kotlinx.coroutines.CancellationException("cancel poll"))
        coEvery { outbox.failed(any(), any()) } returns OutboxStatus.FAILED
        val dispatcher = FlakyTestAuditOutboxDispatcher(outbox, emitterInstance, true, Duration.ofSeconds(5))

        org.assertj.core.api.Assertions.assertThatThrownBy {
            runBlocking { dispatcher.dispatch() }
        }.isInstanceOf(kotlinx.coroutines.CancellationException::class.java)

        coVerify(exactly = 0) { outbox.failed(any(), any()) }
        coVerify(exactly = 0) { outbox.published(any()) }
        verify(exactly = 1) { emitter.send(any()) }
    }

    @Test
    fun `disabled dispatcher does not resolve an unconfigured outgoing channel`(): Unit = runBlocking {
        val emitterInstance = mockk<Instance<Emitter<Record<String, String>>>>()

        FlakyTestAuditOutboxDispatcher(outbox, emitterInstance, false, Duration.ofSeconds(5)).dispatch()

        coVerify(exactly = 0) { outbox.claim(any()) }
        verify(exactly = 0) { emitterInstance.get() }
    }
}
