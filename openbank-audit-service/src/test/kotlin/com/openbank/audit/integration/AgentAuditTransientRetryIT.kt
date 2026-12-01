// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.integration

import com.openbank.audit.application.AuditConsumer
import com.openbank.audit.it.AgentAuditKafkaTestResource
import com.openbank.audit.it.AgentAuditKafkaTestResource.Companion.AGENT_DLQ_TOPIC
import com.openbank.audit.it.AgentAuditKafkaTestResource.Companion.AGENT_TOPIC
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.arc.ClientProxy
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.net.UnknownServiceException
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A record whose persist fails with a CLOSED CONNECTION POOL (the shutdown shape that dead-lettered
 * real audit records) must go through the `delayed-retry-topic` path and be PERSISTED on retry —
 * without a pod restart and without ever reaching the DLQ — while the source partition keeps going.
 *
 * Runs only where Docker is available (CI): Redpanda + Postgres via [AgentAuditKafkaTestResource],
 * which also creates the retry topics. The poison side (straight to the DLQ, no retries) is
 * AgentAuditKafkaPersistenceIT's DLQ test, which would now time out if poison went through the
 * retry topics instead.
 *
 * The Redpanda test broker runs WITHOUT ACLs, so this proves routing and identity, not authorization.
 * ACL coverage for the retry topics and for the retry consumer's own group
 * (`kafka-delayed-retry-topic-<group.id>`) is enforced by the `kafka-acl-coverage` gate.
 */
@QuarkusTest
@TestProfile(AgentAuditKafkaPersistenceIT.RealKafkaProfile::class)
class AgentAuditTransientRetryIT {

    @Inject
    lateinit var auditConsumer: AuditConsumer

    @Test
    fun `a closed pool is retried via the retry topic and the row appears - no DLQ, no restart`() {
        val retried = UUID.randomUUID()
        val later = UUID.randomUUID()
        val real = ClientProxy.unwrap(auditConsumer)
        val failuresLeft = AtomicInteger(1)
        val stub = mockk<AuditConsumer>()
        coEvery { stub.persist(any(), any()) } coAnswers {
            val payload = firstArg<String>()
            if (payload.contains(retried.toString()) && failuresLeft.getAndDecrement() > 0) {
                throw IllegalStateException("flush", UnknownServiceException("ReactiveConnectionPool"))
            }
            real.persist(payload, secondArg())
        }
        QuarkusMock.installMockForType(stub, AuditConsumer::class.java)

        produce(retried)
        produce(later)
        // The partition is not stalled: the record after the failed one persists first.
        awaitRow(later)
        // Then the failed one comes back from the 10 s retry topic and persists.
        awaitRow(retried)

        assertThat(failuresLeft.get()).describedAs("the first attempt must have failed").isLessThanOrEqualTo(0)
        assertThat(dlqContains(retried)).describedAs("a retried record must not be dead-lettered").isFalse()
        // Exactly ONE row for this event, under the producer's id: a redelivery from the retry topic
        // must not be stored again under a different entry id or a different source attribution.
        jdbc().use { c ->
            c.prepareStatement(
                "SELECT entry_id, source_service FROM audit_entries WHERE actor_id = ?",
            ).use { q ->
                q.setString(1, "agent:hold-$retried")
                q.executeQuery().use { rs ->
                    assertThat(rs.next()).isTrue()
                    assertThat(rs.getObject("entry_id")).isEqualTo(retried)
                    assertThat(rs.getString("source_service")).isEqualTo("agent-service")
                    assertThat(rs.next()).describedAs("a second row for the retried event").isFalse()
                }
            }
        }
    }

    private fun envelope(eventId: UUID) = """
        {"eventId":"$eventId","eventType":"agent.mcp.tool_call","aggregateType":"mcp.tool",
         "aggregateId":"acc-1","actorId":"agent:hold-$eventId","actorType":"AI_AGENT",
         "sourceService":"agent-service","occurredAt":"2026-12-01T12:00:00Z","channel":"mcp","actChain":[]}
    """.trimIndent()

    private fun produce(eventId: UUID): Long = KafkaProducer<String, String>(
        mapOf(
            "bootstrap.servers" to config("kafka.bootstrap.servers"),
            "key.serializer" to "org.apache.kafka.common.serialization.StringSerializer",
            "value.serializer" to "org.apache.kafka.common.serialization.StringSerializer",
            "acks" to "all",
        ),
    ).use {
        it.send(ProducerRecord(AGENT_TOPIC, eventId.toString(), envelope(eventId))).get(15, TimeUnit.SECONDS).offset()
    }

    private fun dlqContains(eventId: UUID): Boolean = KafkaConsumer<String, String>(
        mapOf(
            "bootstrap.servers" to config("kafka.bootstrap.servers"),
            "key.deserializer" to "org.apache.kafka.common.serialization.StringDeserializer",
            "value.deserializer" to "org.apache.kafka.common.serialization.StringDeserializer",
            "group.id" to "hold-dlq-probe-${UUID.randomUUID()}",
            "auto.offset.reset" to "earliest",
            "enable.auto.commit" to "false",
        ),
    ).use { dlq ->
        dlq.subscribe(listOf(AGENT_DLQ_TOPIC))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var found = false
        while (!found && System.nanoTime() < deadline) {
            found = dlq.poll(Duration.ofMillis(250)).any { it.value()?.contains(eventId.toString()) == true }
        }
        found
    }

    private fun awaitRow(eventId: UUID) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RETRY_WAIT_SECONDS)
        while (count(eventId) == 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertThat(count(eventId)).describedAs("audit_entries row for $eventId").isEqualTo(1)
    }

    private fun count(eventId: UUID): Int = jdbc().use { connection ->
        connection.prepareStatement("SELECT count(*) FROM audit_entries WHERE entry_id = ?").use { query ->
            query.setObject(1, eventId)
            query.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun config(name: String): String = ConfigProvider.getConfig().getValue(name, String::class.java)

    private fun jdbc() = DriverManager.getConnection(
        config("quarkus.datasource.jdbc.url"),
        config("quarkus.datasource.username"),
        config("quarkus.datasource.password"),
    )

    private companion object {
        const val RETRY_WAIT_SECONDS = 60L
    }
}
