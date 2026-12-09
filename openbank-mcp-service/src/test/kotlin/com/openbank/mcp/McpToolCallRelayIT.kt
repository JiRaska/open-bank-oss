// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.mcp.application.McpToolCallFact
import com.openbank.mcp.infrastructure.telemetry.McpToolCallFactWriter
import com.openbank.mcp.infrastructure.telemetry.McpToolCallFacts
import com.openbank.mcp.infrastructure.telemetry.McpToolCallOutboxRow
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(McpToolCallRelayIT.ToolCallBroker::class)
class McpToolCallRelayIT {
    class ToolCallBroker : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_mcp_tool_call_it"),
            ),
        )

        override fun getConfigOverrides() = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.outbox.dispatch-enabled" to "true",
            "openbank.outbox.poll-interval" to "1s",
            "mp.messaging.outgoing.mcp-tool-call-out.enabled" to "true",
        )
    }

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var db: DataSource

    @Inject lateinit var writer: McpToolCallFactWriter

    @ConfigProperty(name = "kafka.bootstrap.servers")
    lateinit var broker: String

    @Test
    fun `the real scheduler relays a database fact with its party key and synthetic provenance`() {
        val eventId = UUID.randomUUID()
        val partyId = UUID.randomUUID()
        val fact = McpToolCallFact(
            eventId = eventId,
            occurredAt = Instant.now(),
            clientId = "mcp-tool-call-relay-it",
            partyId = partyId,
            tool = "get_balance",
            capability = "read_balances",
            outcome = McpToolCallFact.Outcome.SUCCESS,
            reason = null,
            latencyMs = 12,
            responseBytes = 34,
            synthetic = true,
        )
        writer.insert(
            listOf(
                McpToolCallOutboxRow(
                    eventId = eventId,
                    aggregateId = partyId,
                    payload = McpToolCallFacts.serialize(fact, mapper),
                    synthetic = true,
                ),
            ),
        )

        val config = mapOf(
            "bootstrap.servers" to broker,
            "group.id" to "mcp-tool-call-relay-contract",
            "auto.offset.reset" to "earliest",
        )
        var received: Map<String, Any?>? = null
        var partitionKey: String? = null
        var synthetic: String? = null
        KafkaConsumer(config, StringDeserializer(), StringDeserializer()).use { consumer ->
            consumer.subscribe(listOf("openbank.mcp.customer.tool-calls"))
            val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
            while (received == null && System.nanoTime() < deadline) {
                for (record in consumer.poll(Duration.ofMillis(250))) {
                    partitionKey = record.key()
                    synthetic = record.headers().lastHeader(SyntheticTaint.KAFKA_HEADER)?.value()?.decodeToString()
                    received = mapper.readValue(record.value(), object : TypeReference<Map<String, Any?>>() {})
                }
            }
        }

        val payload = requireNotNull(received) { "the relay did not publish the fact before the deadline" }
        assertThat(payload).containsEntry("eventId", eventId.toString())
            .containsEntry("partyId", partyId.toString())
            .containsEntry("synthetic", true)
        assertThat(partitionKey).isEqualTo(partyId.toString())
        assertThat(synthetic).isEqualTo("true")
        runBlocking {
            withTimeout(Duration.ofSeconds(15).toMillis()) {
                while (!acknowledged(eventId)) delay(100)
            }
        }
    }

    private fun acknowledged(id: UUID): Boolean = db.connection.use { connection ->
        connection.prepareStatement(
            "SELECT 1 FROM mcp_tool_call_outbox WHERE event_id = ? AND status = 'SENT' AND sent_at IS NOT NULL",
        ).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }
    }
}
