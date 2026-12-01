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
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
        coEvery { auditConsumer.persist(any(), any()) } throws failure
        every { message.nack(any()) } returns CompletableFuture.completedFuture(null)

        consumer.consume(message)

        // NACK, not rethrow: this method infers MANUAL acknowledgment, and a rethrown
        // exception bypasses message.nack — the stream cancels instead of handing the record
        // to the dead-letter-queue strategy (AgentAuditKafkaPersistenceIT proves the wedge).
        verify { message.nack(failure) }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `rethrows coroutine cancellation instead of nacking it`(): Unit = runBlocking {
        val message = messageWithoutMetadata()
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
