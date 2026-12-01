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

    @Test
    fun `acknowledges only after durable persistence`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        val payload = "{\"eventId\":\"4d8b95a8-5cf9-4b56-96a1-3eaef222e714\"}"
        every { message.payload } returns payload
        coEvery { auditConsumer.persist(any(), any()) } returns Unit
        every {
            message.getMetadata(io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata::class.java)
        } returns
            java.util.Optional.empty()
        every { message.ack() } returns CompletableFuture.completedFuture(null)

        consumer.consume(message)

        coVerify { auditConsumer.persist(any(), any()) }
        verify { message.ack() }
    }

    @Test
    fun `nacks a failed audit-store write without acknowledging`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        val failure = IllegalStateException("store unavailable")
        every { message.payload } returns "broken"
        every { message.getMetadata(IncomingKafkaRecordMetadata::class.java) } returns Optional.empty()
        coEvery { auditConsumer.persist(any(), any()) } throws failure
        every { message.nack(any()) } returns CompletableFuture.completedFuture(null)

        consumer.consume(message)

        // NACK, not rethrow: this method infers MANUAL acknowledgment, and a rethrown
        // exception bypasses message.nack — the stream cancels instead of handing the record
        // to the dead-letter-queue strategy (AgentAuditKafkaPersistenceIT proves the wedge).
        verify { message.nack(failure) }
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
        every { message.nack(any()) } returns CompletableFuture.completedFuture(null)
        coEvery { auditConsumer.persist(any(), any()) } throws closedPool
        return message
    }

    @Test
    fun `a closed pool on a young record is held - neither acked nor dead-lettered`(): Unit = runBlocking {
        val message = failingMessage(Instant.now())
        consumer.consume(message)
        verify(exactly = 0) { message.nack(any()) }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `a closed pool on a record older than the hold bound is dead-lettered`(): Unit = runBlocking {
        val message = failingMessage(Instant.now().minus(consumer.transientHoldMaxAge).minusSeconds(1))
        consumer.consume(message)
        verify(exactly = 1) { message.nack(closedPool) }
    }

    @Test
    fun `a message without Kafka metadata is never held`(): Unit = runBlocking {
        val message = failingMessage(null)
        consumer.consume(message)
        verify(exactly = 1) { message.nack(closedPool) }
    }

    @Test
    fun `rethrows coroutine cancellation instead of nacking it`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        val cancelled = CancellationException("shutdown")
        every { message.payload } returns "{}"
        coEvery { auditConsumer.persist(any(), any()) } throws cancelled
        every { message.nack(any()) } returns CompletableFuture.completedFuture(null)

        val thrown = assertThrows<CancellationException> { consumer.consume(message) }

        assertSame(cancelled, thrown)
        verify(exactly = 0) { message.nack(any()) }
        verify(exactly = 0) { message.ack() }
    }
}
