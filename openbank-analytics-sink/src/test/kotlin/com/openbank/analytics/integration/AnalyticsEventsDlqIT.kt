// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.integration

import com.openbank.analytics.application.port.out.AnalyticsSink
import com.openbank.analytics.it.RedpandaTestResource
import com.openbank.libs.analytics.AnalyticsEnvelope
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Real Kafka -> production `analytics-events-in` consumer -> configured DLQ, with only the durable
 * sink doubled. The assertion is on BYTES: the dead-lettered value must equal the input value, not a
 * JSON string wrapping it.
 *
 * The defect this pins: `value.deserializer` on this channel is a dotted YAML leaf, which SmallRye's
 * YAML source registers quoted, so the connector never reads it. Without an explicit nested
 * `dead-letter-queue.value.serializer` the DLQ producer's serializer was chosen by the connector, and
 * the parked value was JSON-encoded a second time. A byte-for-byte replay of such a DLQ republishes a
 * JSON string, not an event, to every consumer of the original topic. The sibling `mcp-channel-in`
 * names its serializers explicitly; this channel did not.
 *
 * Deliberately NOT tagged `integration`: that tag is excluded unless `-PwithDocker`, which no workflow
 * sets, so a tagged test never runs in CI. It shares [RedpandaTestResource] with the untagged
 * `AnalyticsSinkBootSmokeIT`, and self-skips (aborted, not failed) when Docker is unavailable.
 */
@QuarkusTest
@TestProfile(AnalyticsEventsDlqIT.EventsProfile::class)
class AnalyticsEventsDlqIT {

    class EventsProfile : QuarkusTestProfile {
        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(RedpandaTestResource::class.java),
        )

        /** Every value is a LITERAL: a test profile loads in a different classloader from the test. */
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.http.test-port" to "0",
        )

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(AlwaysFailingSink::class.java)
    }

    /** No @Priority: selected only by [EventsProfile.getEnabledAlternatives]. */
    @Alternative
    @ApplicationScoped
    class AlwaysFailingSink : AnalyticsSink {
        override suspend fun write(envelope: AnalyticsEnvelope): Unit =
            throw IOException("test: durable ClickHouse remains unavailable")
    }

    @Test
    @Suppress("NestedBlockDepth") // Kafka producer and consumer handles must close after this scenario.
    fun `a sink write failure parks the original record bytes in the DLQ, not a JSON string around them`() {
        val bootstrap = RedpandaTestResource.lastBootstrapServers
            ?: error("RedpandaTestResource did not record its bootstrap servers")
        val connection = mapOf("bootstrap.servers" to bootstrap)
        val key = UUID.randomUUID().toString()
        val payload = event(key)

        KafkaProducer<String, String>(
            connection + mapOf(
                "key.serializer" to STRING_SERIALIZER,
                "value.serializer" to STRING_SERIALIZER,
                "acks" to "all",
            ),
        ).use { producer ->
            KafkaConsumer<String, String>(
                connection + mapOf(
                    "group.id" to "analytics-dlq-proof-${UUID.randomUUID()}",
                    "auto.offset.reset" to "earliest",
                    "enable.auto.commit" to "false",
                    "key.deserializer" to STRING_DESERIALIZER,
                    "value.deserializer" to STRING_DESERIALIZER,
                ),
            ).use { deadLetters ->
                deadLetters.subscribe(listOf(DLQ_TOPIC))
                producer.send(ProducerRecord(INPUT_TOPIC, key, payload)).get(15, TimeUnit.SECONDS)

                val received = mutableListOf<ConsumerRecord<String, String>>()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (received.isEmpty() && System.nanoTime() < deadline) {
                    deadLetters.poll(Duration.ofMillis(250)).forEach { if (it.key() == key) received += it }
                }

                assertThat(received).describedAs("the record was dead-lettered").hasSize(1)
                val parked = received.single()
                // The failure line: a second JSON encoding starts with a quote and escapes every one inside.
                assertThat(parked.value()).doesNotStartWith("\"")
                assertThat(parked.value()).isEqualTo(payload)
                assertThat(parked.key()).isEqualTo(key)
                assertThat(parked.headers().lastHeader("dead-letter-reason")).isNotNull()
            }
        }
    }

    private fun event(id: String): String =
        """{"eventId":"$id","eventType":"KYC_CASE_OPENED","aggregateType":"KYC_CASE","aggregateId":"$id",""" +
            """"occurredAt":"2026-12-01T10:00:00Z","schemaVersion":1,"payload":{"caseId":"$id"}}"""

    companion object {
        private const val INPUT_TOPIC = "openbank.kyc.events"
        private const val DLQ_TOPIC = "openbank.dlq.analytics-sink.analytics-events-in"
        private const val STRING_SERIALIZER = "org.apache.kafka.common.serialization.StringSerializer"
        private const val STRING_DESERIALIZER = "org.apache.kafka.common.serialization.StringDeserializer"
    }
}
