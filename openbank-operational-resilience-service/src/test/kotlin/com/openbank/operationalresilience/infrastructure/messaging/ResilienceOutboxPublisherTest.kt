// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.messaging

import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.persistence.outbox.OutboxStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.smallrye.mutiny.Uni
import io.smallrye.reactive.messaging.MutinyEmitter
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ResilienceOutboxPublisherTest {
    @Test
    fun `publishes original payload with aggregate key and stable event headers`(): Unit = runBlocking {
        val emitter = mockk<MutinyEmitter<String>>()
        val sent = slot<Message<String>>()
        every { emitter.sendMessage(capture(sent)) } returns Uni.createFrom().voidItem()
        val entry = OutboxEntry(
            eventId = UUID.randomUUID(),
            aggregateId = UUID.randomUUID(),
            eventType = "resilience.assessment.v1",
            payload = "{\"revision\":1}",
            status = OutboxStatus.PENDING,
            attemptCount = 0,
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
            updatedAt = Instant.parse("2026-01-01T00:00:00Z"),
            sentAt = null,
            lastError = null,
        )

        ResilienceOutboxPublisher(emitter).publish(entry)

        assertThat(sent.captured.payload).isEqualTo(entry.payload)
        val metadata = sent.captured.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow()
        assertThat(metadata.key).isEqualTo(entry.aggregateId.toString())
        assertThat(String(metadata.headers.lastHeader(OutboxKafkaHeaders.HEADER_EVENT_ID).value()))
            .isEqualTo(entry.eventId.toString())
    }
}
