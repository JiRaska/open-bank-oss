// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.integration

import com.openbank.audit.it.ResilienceKafkaTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

@QuarkusTest
@TestProfile(ResilienceAuditKafkaIT.Profile::class)
class ResilienceAuditKafkaIT {
    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun testResources() =
            listOf(QuarkusTestProfile.TestResourceEntry(ResilienceKafkaTestResource::class.java))
    }

    @Test
    @Suppress("LongMethod", "NestedBlockDepth")
    fun `poison goes to DLQ and transient database failure is retried and persisted`() {
        val eventId = UUID.randomUUID()
        val grantId = UUID.randomUUID()
        val payload = """{"schemaVersion":1,"eventId":"$eventId","eventType":"entity-grant.approved",
            "aggregateId":"$grantId","grantId":"$grantId","occurredAt":"2026-01-01T00:00:00Z",
            "actor":"retry-probe","actorPersonId":"synthetic-person"}
        """.trimIndent()
        val poison = "invalid-${UUID.randomUUID()}"
        sql(
            """CREATE FUNCTION test_resilience_failure() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN IF NEW.entry_id = '$eventId' THEN RAISE EXCEPTION 'synthetic outage' USING ERRCODE = '08006';
            END IF; RETURN NEW; END ${'$'}${'$'}""",
        )
        sql(
            "CREATE TRIGGER test_resilience_failure BEFORE INSERT ON audit_entries FOR EACH ROW EXECUTE FUNCTION test_resilience_failure()",
        )
        val common = mapOf("bootstrap.servers" to config("kafka.bootstrap.servers"))
        try {
            KafkaProducer<String, String>(
                common + mapOf(
                    "key.serializer" to "org.apache.kafka.common.serialization.StringSerializer",
                    "value.serializer" to "org.apache.kafka.common.serialization.StringSerializer",
                    "acks" to "all",
                ),
            ).use { producer ->
                KafkaConsumer<String, String>(
                    common + mapOf(
                        "key.deserializer" to "org.apache.kafka.common.serialization.StringDeserializer",
                        "value.deserializer" to "org.apache.kafka.common.serialization.StringDeserializer",
                        "group.id" to "resilience-probe-${UUID.randomUUID()}",
                        "auto.offset.reset" to "earliest",
                    ),
                ).use { probe ->
                    probe.subscribe(
                        listOf(ResilienceKafkaTestResource.DLQ, ResilienceKafkaTestResource.RETRIES.first()),
                    )
                    producer.send(
                        ProducerRecord(ResilienceKafkaTestResource.INPUT, "key", poison),
                    ).get(15, TimeUnit.SECONDS)
                    producer.send(
                        ProducerRecord(ResilienceKafkaTestResource.INPUT, "key", payload),
                    ).get(15, TimeUnit.SECONDS)
                    val found = mutableMapOf<String, String>()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                    while (found.size < 2 && System.nanoTime() < deadline) {
                        probe.poll(Duration.ofMillis(200)).forEach { found[it.topic()] = it.value() }
                    }
                    assertThat(found[ResilienceKafkaTestResource.DLQ]).isEqualTo(poison)
                    assertThat(found[ResilienceKafkaTestResource.RETRIES.first()]).isEqualTo(payload)
                    assertThat(count(eventId)).isZero()
                    sql("DROP TRIGGER test_resilience_failure ON audit_entries")
                    val retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                    while (count(eventId) == 0 && System.nanoTime() < retryDeadline) Thread.sleep(100)
                    assertThat(count(eventId)).isEqualTo(1)
                }
            }
        } finally {
            sql("DROP TRIGGER IF EXISTS test_resilience_failure ON audit_entries")
            sql("DROP FUNCTION IF EXISTS test_resilience_failure()")
        }
    }

    private fun config(name: String): String = ConfigProvider.getConfig().getValue(name, String::class.java)
    private fun jdbc() = DriverManager.getConnection(
        config("quarkus.datasource.jdbc.url"),
        config("quarkus.datasource.username"),
        config("quarkus.datasource.password"),
    )
    private fun sql(statement: String) = jdbc().use { c -> c.createStatement().use { it.execute(statement) } }
    private fun count(id: UUID): Int = jdbc().use { c ->
        c.prepareStatement("SELECT count(*) FROM audit_entries WHERE entry_id = ?").use { q ->
            q.setObject(1, id)
            q.executeQuery().use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }
}
