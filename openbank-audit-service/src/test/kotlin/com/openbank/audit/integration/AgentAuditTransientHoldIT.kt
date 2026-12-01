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
import org.apache.kafka.clients.admin.Admin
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

/**
 * A record whose persist fails with a CLOSED CONNECTION POOL (the shutdown shape that dead-lettered
 * real audit records) must be HELD: not acked, not dead-lettered, and the group's committed offset
 * must never move past it — while later records still persist.
 *
 * Runs only where Docker is available (CI): Redpanda + Postgres via [AgentAuditKafkaTestResource].
 *
 * What this does NOT show in-process: the eventual redelivery. That happens when the channel goes
 * unhealthy (throttled `unprocessed-record-max-age`) and liveness restarts the pod, or when the
 * partition moves on shutdown — a restart a @QuarkusTest cannot perform on itself. The committed
 * offset staying at the held record is the precondition for that redelivery; idempotent replay of
 * the records after it is covered by AuditDurabilityTest and AgentAuditRedeliveryIT.
 */
@QuarkusTest
@TestProfile(AgentAuditKafkaPersistenceIT.RealKafkaProfile::class)
class AgentAuditTransientHoldIT {

    @Inject
    lateinit var auditConsumer: AuditConsumer

    @Test
    fun `a closed pool holds the record - no DLQ, committed offset never passes it`() {
        val held = UUID.randomUUID()
        val later = UUID.randomUUID()
        val real = ClientProxy.unwrap(auditConsumer)
        val stub = mockk<AuditConsumer>()
        coEvery { stub.persist(any(), any()) } coAnswers {
            val payload = firstArg<String>()
            if (payload.contains(held.toString())) {
                throw IllegalStateException("flush", UnknownServiceException("ReactiveConnectionPool"))
            }
            real.persist(payload, secondArg())
        }
        QuarkusMock.installMockForType(stub, AuditConsumer::class.java)

        val heldOffset = produce(held)
        produce(later)
        awaitRow(later)

        assertThat(count(held)).describedAs("held record must not be persisted while the pool is closed").isZero()
        assertThat(dlqContains(held)).describedAs("held record must not be dead-lettered").isFalse()
        val committed = committedOffset()
        assertThat(committed == null || committed <= heldOffset)
            .describedAs("committed offset $committed must not pass held offset $heldOffset")
            .isTrue()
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

    private fun committedOffset(): Long? =
        Admin.create(mapOf("bootstrap.servers" to config("kafka.bootstrap.servers"))).use { admin ->
            admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(15, TimeUnit.SECONDS)
                .entries.firstOrNull { it.key.topic() == AGENT_TOPIC }?.value?.offset()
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
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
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
        const val GROUP = "audit-service-agent-provenance-it"
    }
}
