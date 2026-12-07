// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.header.internals.RecordHeaders
import org.apache.kafka.common.record.TimestampType
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.util.Optional
import java.util.concurrent.CompletableFuture

class AgentAuditConsumerTest {
    private val auditConsumer = mockk<AuditConsumer>()
    private val consumer = AgentAuditConsumer().also { it.auditConsumer = auditConsumer }

    private fun messageWithoutMetadata(): Message<String> = mockk<Message<String>>().also {
        every { it.getMetadata(IncomingKafkaRecordMetadata::class.java) } returns Optional.empty()
    }

    @Test
    fun `acknowledges only after durable persistence`(): Unit = runBlocking {
        val message = messageWithoutMetadata()
        val payload = "{\"eventId\":\"4d8b95a8-5cf9-4b56-96a1-3eaef222e714\"}"
        every { message.payload } returns payload
        coEvery { auditConsumer.persist(any(), any()) } returns Unit
        every {
            message.getMetadata(io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata::class.java)
        } returns
            java.util.Optional.empty()
        every { message.ack() } returns CompletableFuture.completedFuture(null)

        consumer.consume(message)

        coVerify { auditConsumer.persist(payload, EventAddress.NONE) }
        verify { message.ack() }
    }

    @Test
    fun `nacks a failed audit-store write without acknowledging`(): Unit = runBlocking {
        val message = messageWithoutMetadata()
        val failure = IllegalStateException("store unavailable")
        every { message.payload } returns "broken"
        every { message.getMetadata(IncomingKafkaRecordMetadata::class.java) } returns Optional.empty()
        coEvery { auditConsumer.persist(any(), any()) } throws failure
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)

        consumer.consume(message)

        // NACK, not rethrow: this method infers MANUAL acknowledgment, and a rethrown
        // exception bypasses message.nack — the stream cancels instead of handing the record
        // to the dead-letter-queue strategy (AgentAuditKafkaPersistenceIT proves the wedge).
        verify { message.nack(failure, any()) }
        verify(exactly = 0) { message.ack() }
    }

    private val closedPool = RuntimeException("flush", java.net.UnknownServiceException("ReactiveConnectionPool"))

    private fun failingMessage(timestamp: Instant?): Message<String> {
        val message = mockk<Message<String>>()
        every { message.payload } returns "{}"
        val meta = timestamp?.let {
            IncomingKafkaRecordMetadata<String, String>(
                ConsumerRecord(
                    "openbank.agent.audit.events", 0, 7L, it.toEpochMilli(), TimestampType.CREATE_TIME,
                    0, 0, null as String?, "{}", RecordHeaders(), Optional.empty(),
                ),
                "agent-audit-events-in",
            )
        }
        every { message.getMetadata(IncomingKafkaRecordMetadata::class.java) } returns Optional.ofNullable(meta)
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)
        coEvery { auditConsumer.persist(any(), any()) } throws closedPool
        return message
    }

    @Test
    fun `a closed pool is routed to the retry topics - no DLQ override, no ack`(): Unit = runBlocking {
        val message = failingMessage(Instant.now())
        consumer.consume(message)
        verify(exactly = 1) {
            message.nack(closedPool, match { !it.get(OutgoingKafkaRecordMetadata::class.java).isPresent })
        }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `a poison failure is sent straight to the DLQ topic`(): Unit = runBlocking {
        val message = failingMessage(Instant.now())
        val poison = IllegalArgumentException("not JSON: connection refused")
        coEvery { auditConsumer.persist(any(), any()) } throws poison
        consumer.consume(message)
        verify(exactly = 1) {
            message.nack(
                poison,
                match {
                    it.get(OutgoingKafkaRecordMetadata::class.java).map { m -> m.topic }.orElse(null) ==
                        AGENT_AUDIT_DLQ_TOPIC
                },
            )
        }
    }

    // ADR-0401 D5: delegation-service's audit chain rides the same strict path on its own channel.

    @Test
    fun `delegation chain - a poison record goes to its own DLQ, never acknowledged`(): Unit = runBlocking {
        val message = failingMessage(Instant.now())
        val poison = IllegalArgumentException("not JSON")
        coEvery { auditConsumer.persist(any(), any()) } throws poison
        consumer.consumeDelegationChain(message)
        verify(exactly = 1) {
            message.nack(
                poison,
                match {
                    it.get(OutgoingKafkaRecordMetadata::class.java).map { m -> m.topic }.orElse(null) ==
                        DELEGATION_AUDIT_DLQ_TOPIC
                },
            )
        }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `delegation chain - a closed pool takes the retry topics, not the DLQ`(): Unit = runBlocking {
        val message = failingMessage(Instant.now())
        consumer.consumeDelegationChain(message)
        verify(exactly = 1) {
            message.nack(closedPool, match { !it.get(OutgoingKafkaRecordMetadata::class.java).isPresent })
        }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `delegation chain - a persisted envelope is acknowledged`(): Unit = runBlocking {
        val message = messageWithoutMetadata()
        every { message.payload } returns "{}"
        coEvery { auditConsumer.persist(any(), any()) } returns Unit
        every { message.ack() } returns CompletableFuture.completedFuture(null)
        consumer.consumeDelegationChain(message)
        verify(exactly = 1) { message.ack() }
    }

    @Test
    fun `rethrows coroutine cancellation instead of nacking it`(): Unit = runBlocking {
        val message = messageWithoutMetadata()
        val cancelled = CancellationException("shutdown")
        every { message.payload } returns "{}"
        coEvery { auditConsumer.persist(any(), any()) } throws cancelled
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)

        val thrown = assertThrows<CancellationException> { consumer.consume(message) }

        assertSame(cancelled, thrown)
        verify(exactly = 0) { message.nack(any(), any()) }
        verify(exactly = 0) { message.ack() }
    }
}
