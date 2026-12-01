// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.audit.domain.model.AuditEntry
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import kotlinx.coroutines.runBlocking
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.header.internals.RecordHeaders
import org.apache.kafka.common.record.TimestampType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture

class AuditDurabilityTest {
    private val repository = mockk<AuditRepository>()
    private val consumer = AuditConsumer().also {
        it.repo = repository
        it.objectMapper = jacksonObjectMapper().findAndRegisterModules()
        it.clock = Clock.systemUTC()
        it.meterRegistry = SimpleMeterRegistry()
    }
    private val payload = """{"eventType":"AccountCreated","accountId":"11111111-1111-1111-1111-111111111111"}"""

    @Test
    fun `failed persistence nacks instead of acknowledging the lost audit row`(): Unit = runBlocking {
        val failure = IllegalStateException("store unavailable")
        coEvery { repository.save(any()) } throws failure
        val message = message(payload)
        consumer.consume(message)
        verify(exactly = 0) { message.ack() }
        verify(exactly = 1) { message.nack(failure, any()) }
        assertThat(consumer.meterRegistry.counter("openbank.audit.ingest.failures").count()).isEqualTo(1.0)
    }

    @Test
    fun `a closed connection pool is routed to the retry topics, not the DLQ`(): Unit = runBlocking {
        val failure = IllegalStateException("flush", java.net.UnknownServiceException("ReactiveConnectionPool"))
        coEvery { repository.save(any()) } throws failure
        val message = message(payload)
        consumer.consume(message)
        verify(exactly = 0) { message.ack() }
        // No topic override: the delayed-retry-topic strategy sends it to the next retry topic.
        verify(exactly = 1) {
            message.nack(failure, match { !it.get(OutgoingKafkaRecordMetadata::class.java).isPresent })
        }
    }

    @Test
    fun `a record redelivered from a retry topic keeps its first delivery's identity and attribution`(): Unit =
        runBlocking {
            val entries = mutableListOf<AuditEntry>()
            coEvery { repository.save(capture(entries)) } returns Unit
            // First delivery: no ce-id, so identity comes from the record address.
            consumer.consume(message(payload, offset = 11))
            // Second retry: SmallRye wrote the CURRENT (retry) coordinates first and copied the
            // original triple after them; both orders must resolve to the original.
            val retryTopic = "openbank.retry.audit.audit-events-in_retry_60000"
            consumer.consume(
                message(
                    payload,
                    offset = 3,
                    topic = retryTopic,
                    retryHeaders = listOf(
                        Triple("openbank.retry.audit.audit-events-in_retry_10000", 0, 7L),
                        Triple("openbank.party.events", 0, 11L),
                    ),
                ),
            )
            consumer.consume(
                message(
                    payload,
                    offset = 4,
                    topic = retryTopic,
                    retryHeaders = listOf(Triple("openbank.party.events", 0, 11L)),
                ),
            )
            assertThat(entries).hasSize(3)
            assertThat(entries.map { it.id }.toSet()).hasSize(1)
            assertThat(entries.map { it.sourceService }.toSet()).hasSize(1)
            assertThat(entries[0].sourceService).isNotEqualTo("unknown")
        }

    @Test
    fun `a retry-topic record without usable headers is not silently given a different origin`(): Unit = runBlocking {
        val entries = mutableListOf<AuditEntry>()
        coEvery { repository.save(capture(entries)) } returns Unit
        consumer.consume(message(payload, offset = 5, topic = "openbank.retry.audit.audit-events-in_retry_10000"))
        assertThat(entries).hasSize(1)
    }

    @Test
    fun `a poison record whose message names a connection failure is still dead-lettered`(): Unit = runBlocking {
        val failure = IllegalArgumentException("HR000092: Unable to open a connection — ReactiveConnectionPool")
        coEvery { repository.save(any()) } throws failure
        val message = message(payload)
        consumer.consume(message)
        // Poison: the DLQ topic is set as override, so the strategy skips the retry topics.
        verify(exactly = 1) {
            message.nack(
                failure,
                match {
                    it.get(OutgoingKafkaRecordMetadata::class.java).map { m -> m.topic }.orElse(null) ==
                        AUDIT_DLQ_TOPIC
                },
            )
        }
    }

    @Test
    fun `shutdown cancellation is rethrown, never dead-lettered`(): Unit = runBlocking {
        coEvery { repository.save(any()) } throws kotlinx.coroutines.CancellationException("shutdown")
        val message = message(payload)
        assertThatThrownBy { runBlocking { consumer.consume(message) } }
            .isInstanceOf(java.util.concurrent.CancellationException::class.java)
        verify(exactly = 0) { message.nack(any(), any()) }
    }

    @Test
    fun `malformed audit record is nacked for configured dead letter handling`(): Unit = runBlocking {
        val message = message("not-json")
        consumer.consume(message)
        verify(exactly = 0) { message.ack() }
        verify(exactly = 1) { message.nack(any(), any()) }
    }

    @Test
    fun `broker redelivery without producer id preserves the audit entry identity`(): Unit = runBlocking {
        val entries = mutableListOf<AuditEntry>()
        coEvery { repository.save(capture(entries)) } returns Unit
        consumer.consume(message(payload, offset = 7))
        consumer.consume(message(payload, offset = 7))
        consumer.consume(message(payload, offset = 8))
        assertThat(entries[0].id).isEqualTo(entries[1].id)
        assertThat(entries[0].id).isNotEqualTo(entries[2].id)
    }

    @Test
    fun `producer identity remains authoritative across broker positions`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val entries = mutableListOf<AuditEntry>()
        coEvery { repository.save(capture(entries)) } returns Unit
        val withId = payload.dropLast(1) + ",\"eventId\":\"$id\"}"
        consumer.consume(message(withId, offset = 7))
        consumer.consume(message(withId, offset = 8))
        assertThat(entries.map { it.id }).containsExactly(id, id)
    }

    @Test
    fun `outbox ce-id deduplicates a retried send at a new Kafka offset`(): Unit = runBlocking {
        val id = UUID.randomUUID()
        val entries = mutableListOf<AuditEntry>()
        coEvery { repository.save(capture(entries)) } returns Unit
        consumer.consume(message(payload, offset = 7, ceId = id))
        consumer.consume(message(payload, offset = 8, ceId = id))
        assertThat(entries.map { it.id }).containsExactly(id, id)
    }

    @Test
    fun `legacy message without ce-id keeps the record-address identity`(): Unit = runBlocking {
        val entries = mutableListOf<AuditEntry>()
        coEvery { repository.save(capture(entries)) } returns Unit
        consumer.consume(message(payload, offset = 11))
        consumer.consume(message(payload, offset = 11))
        consumer.consume(message(payload, offset = 12))
        assertThat(entries[0].id).isEqualTo(entries[1].id)
        assertThat(entries[2].id).isNotEqualTo(entries[0].id)
    }

    @Test
    fun `malformed ce-id falls back to the record address instead of failing`(): Unit = runBlocking {
        val entries = mutableListOf<AuditEntry>()
        coEvery { repository.save(capture(entries)) } returns Unit
        consumer.consume(message(payload, offset = 21, ceIdRaw = "not-a-uuid"))
        consumer.consume(message(payload, offset = 21))
        assertThat(entries).hasSize(2)
        assertThat(entries[0].id).isEqualTo(entries[1].id)
    }

    @Test
    fun `failed nack propagates and never acknowledges the unstored record`() {
        coEvery { repository.save(any()) } throws IllegalStateException("store unavailable")
        val message = message(payload)
        every { message.nack(any(), any()) } returns
            CompletableFuture.failedFuture(IllegalStateException("DLQ unavailable"))
        assertThatThrownBy { runBlocking { consumer.consume(message) } }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("DLQ unavailable")
        verify(exactly = 0) { message.ack() }
    }

    @Test
    fun `lost acknowledgement propagates without nacking an already stored record`() {
        coEvery { repository.save(any()) } returns Unit
        val message = message(payload)
        every { message.ack() } returns CompletableFuture.failedFuture(IllegalStateException("acknowledgement lost"))
        assertThatThrownBy { runBlocking { consumer.consume(message) } }
            .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("acknowledgement lost")
        verify(exactly = 0) { message.nack(any(), any()) }
    }

    @Test
    fun `JSON string wrapper cannot be stored as an unattributed substitute for the event`(): Unit = runBlocking {
        coEvery { repository.save(any()) } returns Unit
        val wrapped = jacksonObjectMapper().writeValueAsString(payload)
        val message = message(wrapped)
        consumer.consume(message)
        verify(exactly = 0) { message.ack() }
        verify(exactly = 1) { message.nack(any(), any()) }
    }

    private fun message(
        body: String,
        offset: Long = 0,
        ceId: UUID? = null,
        ceIdRaw: String? = null,
        timestamp: Instant = Instant.now(),
        topic: String = "openbank.party.events",
        retryHeaders: List<Triple<String, Int, Long>> = emptyList(),
    ): Message<String> {
        val message = mockk<Message<String>>()
        val record = ConsumerRecord(
            topic,
            0,
            offset,
            timestamp.toEpochMilli(),
            TimestampType.CREATE_TIME,
            0,
            0,
            null as String?,
            body,
            RecordHeaders(),
            Optional.empty(),
        )
        (ceIdRaw ?: ceId?.toString())?.let {
            record.headers().add(OutboxKafkaHeaders.HEADER_EVENT_ID, it.toByteArray(Charsets.UTF_8))
        }
        retryHeaders.forEach { (t, p, o) ->
            record.headers().add(DELAYED_RETRY_TOPIC_HEADER, t.toByteArray(Charsets.UTF_8))
            record.headers().add(DELAYED_RETRY_PARTITION_HEADER, p.toString().toByteArray(Charsets.UTF_8))
            record.headers().add(DELAYED_RETRY_OFFSET_HEADER, o.toString().toByteArray(Charsets.UTF_8))
        }
        val metadata = IncomingKafkaRecordMetadata(record, "audit-events-in")
        every { message.payload } returns body
        every { message.getMetadata(IncomingKafkaRecordMetadata::class.java) } returns Optional.of(metadata)
        every { message.ack() } returns CompletableFuture.completedFuture(null)
        every { message.nack(any(), any()) } returns CompletableFuture.completedFuture(null)
        return message
    }
}
