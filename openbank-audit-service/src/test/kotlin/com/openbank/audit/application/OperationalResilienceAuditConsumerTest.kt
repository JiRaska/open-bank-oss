// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.audit.infrastructure.persistence.AuditRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CompletableFuture

class OperationalResilienceAuditConsumerTest {
    private val repository = mockk<AuditRepository>()
    private val consumer = OperationalResilienceAuditConsumer(jacksonObjectMapper(), repository, Clock.systemUTC())
    private val payload = """
        {"schemaVersion":1,"eventId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
         "eventType":"entity-grant.approved","aggregateId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
         "grantId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb","occurredAt":"2026-01-01T00:00:00Z",
         "actor":"account","actorPersonId":"person"}
    """.trimIndent()

    @Test
    fun `persisted valid event is acknowledged`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        every { message.payload } returns payload
        every { message.ack() } returns CompletableFuture.completedFuture(null)
        coEvery { repository.save(any()) } returns Unit
        consumer.consume(message)
        coVerify(exactly = 1) { repository.save(match { it.eventType == "entity-grant.approved" }) }
        verify(exactly = 1) { message.ack() }
    }

    @Test
    fun `unknown or malformed event is never persisted or acknowledged`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        every { message.payload } returns payload.replace("entity-grant.approved", "unknown")
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)
        consumer.consume(message)
        coVerify(exactly = 0) { repository.save(any()) }
        verify(exactly = 1) { message.nack(any(), any()) }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `bia supersede event is persisted`(): Unit = runBlocking {
        val assessmentId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        val supersede = """
            {"schemaVersion":1,"eventId":"dddddddd-dddd-dddd-dddd-dddddddddddd",
             "eventType":"bia.supersede","aggregateId":"$assessmentId",
             "assessmentId":"$assessmentId","revision":1,"entityId":"entity","establishmentId":"branch",
             "action":"SUPERSEDE","occurredAt":"2026-01-01T00:00:00Z",
             "actor":"account","actorPersonId":"person"}
        """.trimIndent()
        coEvery { repository.save(any()) } returns Unit
        consumer.persist(supersede)
        coVerify(exactly = 1) { repository.save(match { it.eventType == "bia.supersede" }) }
    }

    @Test
    fun `storage failure does not acknowledge the event`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        every { message.payload } returns payload
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)
        coEvery { repository.save(any()) } throws IllegalStateException("unavailable")
        consumer.consume(message)
        verify(exactly = 1) { message.nack(any(), any()) }
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `BIA event rejects approval with invalid revision and action`(): Unit = runBlocking {
        val message = mockk<Message<String>>()
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)
        every {
            message.payload
        } returns """
            {"schemaVersion":1,"eventId":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
             "eventType":"bia.approve","aggregateId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
             "assessmentId":"bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", "revision":0,
             "entityId":"entity","establishmentId":"establishment","action":"APPROVE",
             "occurredAt":"2026-01-01T00:00:00Z","actor":"account","actorPersonId":"person"}
        """.trimIndent()
        consumer.consume(message)
        coVerify(exactly = 0) { repository.save(any()) }
        verify(exactly = 1) { message.nack(any(), any()) }
        verify(exactly = 0) { message.ack() }
    }
}
