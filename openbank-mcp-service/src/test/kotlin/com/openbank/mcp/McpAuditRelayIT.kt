// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.HashLinkedOutboxAuditEventPublisher
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.mcp.infrastructure.audit.McpDurableAuditPublisher
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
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
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(McpAuditRelayIT.AuditBroker::class)
class McpAuditRelayIT {
    class AuditBroker : QuarkusTestProfile {
        override fun getEnabledAlternatives() = setOf(McpDurableAuditPublisher::class.java)

        override fun disableGlobalTestResources() = true

        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf(
                    "db" to "openbank_mcp_audit_it",
                ),
            ),
        )

        override fun getConfigOverrides() = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.synthetic.trusted-principals" to CANARY,
            "openbank.outbox.dispatch-enabled" to "true",
            "openbank.outbox.poll-interval" to "1s",
            "mp.messaging.outgoing.mcp-audit-out.enabled" to "true",
        )
    }

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var db: DataSource

    @ConfigProperty(name = "kafka.bootstrap.servers")
    lateinit var broker: String

    @Test
    @TestSecurity(user = CANARY)
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "mcp-audit-canary"),
            Claim(key = "preferred_username", value = CANARY),
            Claim(key = "sub", value = "agent:audit-canary"),
            Claim(key = "aud", value = "openbank-mcp-service"),
            Claim(key = "consent_id", value = "audit-fixture"),
        ],
    )
    fun `the real scheduler preserves ordered audit links and their trusted synthetic provenance`() {
        val discovery = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        given().contentType(ContentType.JSON).header(SyntheticTaint.KAFKA_HEADER, "true")
            .body(discovery).post("/mcp").then().statusCode(200)
        given().contentType(ContentType.JSON).body(discovery).post("/mcp").then().statusCode(200)
        val events = db.connection.use { connection ->
            connection.createStatement().use { query ->
                query.executeQuery("SELECT event_id, synthetic FROM mcp_audit_outbox ORDER BY chain_seq").use { rows ->
                    buildList {
                        while (rows.next()) add(rows.getObject(1, UUID::class.java) to rows.getBoolean(2))
                    }
                }
            }
        }
        assertThat(events.map { it.second }).containsExactly(true, false)
        val headers = mutableListOf<String?>()
        val received = mutableListOf<Map<String, Any?>>()
        val partitionKey = HashLinkedOutboxAuditEventPublisher.producerAggregateId("mcp-service").toString()
        val config = mapOf(
            "bootstrap.servers" to broker,
            "group.id" to "mcp-audit-contract",
            "auto.offset.reset" to "earliest",
        )
        KafkaConsumer(config, StringDeserializer(), StringDeserializer()).use { consumer ->
            consumer.subscribe(listOf("openbank.agent.audit.events"))
            val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
            while (received.size < events.size && System.nanoTime() < deadline) {
                for (record in consumer.poll(Duration.ofMillis(250))) {
                    assertThat(record.key()).isEqualTo(partitionKey)
                    headers.add(record.headers().lastHeader(SyntheticTaint.KAFKA_HEADER)?.value()?.decodeToString())
                    received.add(mapper.readValue(record.value(), object : TypeReference<Map<String, Any?>>() {}))
                }
            }
        }
        assertThat(received.map { it["eventId"] }).containsExactlyElementsOf(events.map { it.first.toString() })
        assertThat(received.map { it["sourceService"] }).containsOnly("mcp-service")
        assertThat(received.map { it["producer"] }).containsOnly("mcp-service")
        assertThat(headers).containsExactly("true", null)
        assertThat(AuditChain.verify(received).intact).isTrue()
        runBlocking {
            withTimeout(Duration.ofSeconds(15).toMillis()) {
                while (!events.all { acknowledged(it.first) }) delay(100)
            }
        }
    }

    private fun acknowledged(id: UUID): Boolean = db.connection.use { connection ->
        connection.prepareStatement(
            "SELECT 1 FROM mcp_audit_outbox WHERE event_id = ? AND status = 'SENT' AND sent_at IS NOT NULL",
        ).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }
    }

    private companion object {
        const val CANARY = "service-account-mcp-audit-canary"
    }
}
