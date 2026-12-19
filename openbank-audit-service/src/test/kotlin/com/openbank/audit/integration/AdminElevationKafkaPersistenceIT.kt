// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.integration

import com.openbank.audit.it.AdminElevationKafkaTestResource
import com.openbank.audit.it.AdminElevationKafkaTestResource.Companion.GROUP_ID
import com.openbank.audit.it.AdminElevationKafkaTestResource.Companion.SOURCE_TOPIC
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Real Redpanda consumer path: wire payload -> strict consumer -> audit row + independent watermark. */
@QuarkusTest
@TestProfile(AdminElevationKafkaPersistenceIT.RealKafkaProfile::class)
class AdminElevationKafkaPersistenceIT {
    class RealKafkaProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun testResources() =
            listOf(QuarkusTestProfile.TestResourceEntry(AdminElevationKafkaTestResource::class.java))
    }

    @Test
    fun `the deployed Kafka channel persists a byte identical commitment and exact redelivery`() {
        val eventId = UUID.randomUUID()
        val payload = commitment(eventId)

        publish(payload)
        awaitWatermark(eventId)
        val redeliveredOffset = publish(payload)
        awaitCommittedOffset(redeliveredOffset)

        jdbc().use { db ->
            db.prepareStatement(
                "SELECT a.payload, w.seq, w.hash, w.event_id " +
                    "FROM audit_entries a JOIN audit_producer_watermark w ON w.event_id = a.entry_id " +
                    "WHERE a.entry_id = ?",
            ).use { query ->
                query.setObject(1, eventId)
                query.executeQuery().use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString("payload")).isEqualTo(payload)
                    assertThat(rows.getLong("seq")).isEqualTo(1)
                    assertThat(rows.getString("hash")).isEqualTo("a".repeat(64))
                    assertThat(rows.getObject("event_id", UUID::class.java)).isEqualTo(eventId)
                }
            }
            db.prepareStatement("SELECT count(*) FROM audit_entries WHERE entry_id = ?").use { query ->
                query.setObject(1, eventId)
                query.executeQuery().use { rows ->
                    rows.next()
                    assertThat(rows.getInt(1)).isEqualTo(1)
                }
            }
        }
    }

    private fun commitment(eventId: UUID) =
        """{"eventId":"$eventId","schemaVersion":1,"eventType":"ADMIN_ELEVATION_AUDIT_COMMITTED",""" +
            """"aggregateType":"LEGAL_ADMIN_ELEVATION","aggregateId":"${UUID.randomUUID()}",""" +
            """"actorId":"transport-it","actorType":"HUMAN","sourceService":"legal-process-service",""" +
            """"producer":"legal-process-service","occurredAt":"2026-01-01T00:00:00Z",""" +
            """"seq":1,"prevHash":"${"0".repeat(64)}","hash":"${"a".repeat(64)}","operation":"REQUESTED"}"""

    private fun publish(payload: String): Long = KafkaProducer<String, String>(
        mapOf(
            "bootstrap.servers" to config("kafka.bootstrap.servers"),
            "key.serializer" to "org.apache.kafka.common.serialization.StringSerializer",
            "value.serializer" to "org.apache.kafka.common.serialization.StringSerializer",
            "acks" to "all",
        ),
    ).use { producer ->
        producer.send(ProducerRecord(SOURCE_TOPIC, "legal-process-service", payload))
            .get(15, TimeUnit.SECONDS).offset()
    }

    private fun awaitWatermark(eventId: UUID) {
        val deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos()
        while (System.nanoTime() < deadline) {
            if (watermarkExists(eventId)) return
            Thread.sleep(50)
        }
        throw AssertionError("watermark for $eventId did not arrive through the real Kafka consumer")
    }

    private fun watermarkExists(eventId: UUID): Boolean = jdbc().use { db ->
        db.prepareStatement("SELECT 1 FROM audit_producer_watermark WHERE event_id = ?").use { query ->
            query.setObject(1, eventId)
            query.executeQuery().use { it.next() }
        }
    }

    private fun awaitCommittedOffset(redeliveredOffset: Long) {
        Admin.create(mapOf("bootstrap.servers" to config("kafka.bootstrap.servers"))).use { admin ->
            val partition = TopicPartition(SOURCE_TOPIC, 0)
            val deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos()
            while (System.nanoTime() < deadline) {
                val committed = admin.listConsumerGroupOffsets(GROUP_ID)
                    .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS)[partition]?.offset()
                if (committed != null && committed > redeliveredOffset) return
                Thread.sleep(50)
            }
        }
        throw AssertionError("consumer group did not acknowledge the exact redelivery")
    }

    private fun config(name: String): String = ConfigProvider.getConfig().getValue(name, String::class.java)

    private fun jdbc() = DriverManager.getConnection(
        config("quarkus.datasource.jdbc.url"),
        config("quarkus.datasource.username"),
        config("quarkus.datasource.password"),
    )
}
