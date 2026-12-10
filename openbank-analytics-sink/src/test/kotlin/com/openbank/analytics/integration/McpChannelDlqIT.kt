// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.integration

import com.openbank.analytics.application.mcp.McpToolCallRow
import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.application.port.out.PartyRefDeriver
import com.openbank.analytics.it.RedpandaTestResource
import com.openbank.libs.analytics.AggregateKey
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real Kafka -> production MCP consumer -> configured DLQ, with only its durable dependencies doubled. */
@Tag("integration")
@QuarkusTest
@TestProfile(McpChannelDlqIT.McpProfile::class)
class McpChannelDlqIT {

    class McpProfile : QuarkusTestProfile {
        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(RedpandaTestResource::class.java),
        )

        /** Every value is a LITERAL: a test profile loads in a different classloader from the test. */
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "mp.messaging.incoming.analytics-events-in.enabled" to "false",
            "mp.messaging.incoming.mcp-channel-in.enabled" to "true",
            "mp.messaging.incoming.mcp-channel-in.group.id" to "analytics-sink-mcp",
            "mp.messaging.incoming.mcp-channel-in.auto.offset.reset" to "earliest",
            "quarkus.http.test-port" to "0",
        )

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(
            AvailablePartyRefs::class.java,
            DurableErasedSubjects::class.java,
            CapableCryptoErasure::class.java,
            AlwaysFailingToolCalls::class.java,
        )
    }

    /** No @Priority: these doubles are selected only by [McpProfile.getEnabledAlternatives]. */
    @Alternative
    @ApplicationScoped
    class AvailablePartyRefs : PartyRefDeriver {
        override val available: Boolean = true
        override suspend fun deriveOrCreate(partyId: String): String = "a".repeat(64)
        override suspend fun deriveExisting(partyId: String): String = "a".repeat(64)
        override fun evict(partyId: String) = Unit
    }

    @Alternative
    @ApplicationScoped
    class DurableErasedSubjects : ErasedSubjects {
        override val durable: Boolean = true
        override suspend fun isErased(aggregateType: String, subjectId: String): Boolean = false
        override suspend fun record(aggregateType: String, subjectId: String) = Unit
    }

    @Alternative
    @ApplicationScoped
    class CapableCryptoErasure : CryptoErasure {
        override suspend fun erase(key: AggregateKey): Long = 1
    }

    @Alternative
    @ApplicationScoped
    class AlwaysFailingToolCalls : McpToolCallSink {
        val attempts = AtomicInteger()
        override val durable: Boolean = true

        override suspend fun write(rows: List<McpToolCallRow>) {
            attempts.incrementAndGet()
            throw IOException("test: durable ClickHouse remains unavailable")
        }
    }

    @Inject lateinit var toolCalls: AlwaysFailingToolCalls

    @Test
    fun `persistent write failure joins the mcp group and parks the original record in its explicit DLQ`() {
        val bootstrap = RedpandaTestResource.lastBootstrapServers
            ?: error("RedpandaTestResource did not record its bootstrap servers")
        val connection = mapOf("bootstrap.servers" to bootstrap)
        val payload = toolCallFact()

        AdminClient.create(connection).use { admin ->
            publishAndAssertDeadLetter(connection, payload)
            val groups = admin.listGroups().all().get(10, TimeUnit.SECONDS).map { it.groupId() }
            assertThat(groups).contains(EXPECTED_GROUP_ID)
        }
    }

    @Suppress("NestedBlockDepth") // Kafka producer and consumer handles must close after this scenario.
    private fun publishAndAssertDeadLetter(connection: Map<String, String>, payload: String) {
        KafkaProducer<String, String>(
            connection + mapOf(
                "key.serializer" to STRING_SERIALIZER,
                "value.serializer" to STRING_SERIALIZER,
                "acks" to "all",
            ),
        ).use { producer ->
            KafkaConsumer<String, String>(
                connection + mapOf(
                    "group.id" to "mcp-dlq-proof-${UUID.randomUUID()}",
                    "auto.offset.reset" to "earliest",
                    "enable.auto.commit" to "false",
                    "key.deserializer" to STRING_DESERIALIZER,
                    "value.deserializer" to STRING_DESERIALIZER,
                ),
            ).use { deadLetters ->
                deadLetters.subscribe(listOf(DLQ_TOPIC))
                producer.send(ProducerRecord(TOOL_CALL_TOPIC, EVENT_ID, payload)).get(15, TimeUnit.SECONDS)

                val received = mutableListOf<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>>()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
                while (received.isEmpty() && System.nanoTime() < deadline) {
                    deadLetters.poll(Duration.ofMillis(250)).forEach { received += it }
                }

                assertThat(received.map { it.value() }).containsExactly(payload)
                assertThat(received.single().headers().lastHeader("dead-letter-reason")).isNotNull()
                assertThat(toolCalls.attempts.get()).isEqualTo(3)
            }
        }
    }

    private fun toolCallFact(): String =
        """{"schemaVersion":1,"eventId":"$EVENT_ID","occurredAt":"2026-12-01T10:00:00Z",""" +
            """"channel":"customer","clientId":"acme","partyId":"$PARTY_ID","tool":"accounts.list",""" +
            """"capability":"accounts:read","outcome":"SUCCESS","reason":null,"latencyMs":120,""" +
            """"responseBytes":2048,"synthetic":false}"""

    companion object {
        private const val EXPECTED_GROUP_ID = "analytics-sink-mcp"
        private const val TOOL_CALL_TOPIC = "openbank.mcp.customer.tool-calls"
        private const val DLQ_TOPIC = "openbank.dlq.analytics-sink.mcp-channel-in"
        private const val EVENT_ID = "0193a6f0-0000-7000-8000-0000000000dd"
        private const val PARTY_ID = "7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61"
        private const val STRING_SERIALIZER = "org.apache.kafka.common.serialization.StringSerializer"
        private const val STRING_DESERIALIZER = "org.apache.kafka.common.serialization.StringDeserializer"
    }
}
