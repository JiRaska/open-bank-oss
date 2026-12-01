// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.audit.McpDurableAuditPublisher
import io.quarkus.narayana.jta.QuarkusTransaction
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.context.ManagedExecutor
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@TestProfile(McpAuditChainOutboxIT.DurableAudit::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpAuditChainOutboxIT {
    class DurableAudit : QuarkusTestProfile {
        override fun getEnabledAlternatives() = setOf(McpDurableAuditPublisher::class.java)
    }

    @Inject lateinit var db: DataSource

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var publisher: AuditEventPublisher

    @Inject lateinit var executor: ManagedExecutor

    @Test
    @TestSecurity(user = "agent:test-agent")
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "agent:test-agent"),
            Claim(key = "aud", value = "openbank-mcp-service"),
            Claim(key = "consent_id", value = "consent-audit-fixture"),
        ],
    )
    fun `a normal HTTP tool call commits one independently verifiable envelope while delivery is paused`() {
        val before = envelopes().size
        given().contentType(ContentType.JSON)
            .body(
                """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_accounts","arguments":{"example":"sample-value"}}}""",
            )
            .post("/mcp").then().statusCode(200)
        val rows = envelopes()
        assertThat(rows).hasSize(before + 1)
        assertThat(AuditChain.verify(rows).intact).isTrue()
        val envelope = rows.last()
        assertThat(envelope).containsEntry("eventType", "mcp.tool.call")
            .containsEntry("resourceId", "list_accounts").containsEntry("channel", "mcp")
            .containsEntry("sourceService", "mcp-service").containsEntry("producer", "mcp-service")
        val encoded = mapper.writeValueAsString(envelope)
        assertThat(
            encoded,
        ).doesNotContain("sample-value", "example", "agent:test-agent", "consent-audit-fixture", "argument_keys")
        assertThat(pending(UUID.fromString(envelope["eventId"].toString()))).isTrue()
    }

    @Test
    fun `a rollback leaves neither a row nor a sequence gap and repeating a committed event is idempotent`() {
        val first = event()
        val second = event()
        val before = envelopes().size
        QuarkusTransaction.begin()
        try {
            runBlocking { publisher.publish(first) }
        } finally {
            QuarkusTransaction.rollback()
        }
        assertThat(pending(first.eventId)).isFalse()
        runBlocking {
            publisher.publish(second)
            publisher.publish(second)
        }
        val rows = envelopes()
        assertThat(rows).hasSize(before + 1)
        assertThat(AuditChain.verify(rows).intact).isTrue()
        assertThat(pending(second.eventId)).isTrue()
    }

    @Test
    fun `parallel appends preserve every distinct event in one verifiable chain`() {
        val events = List(4) { event() }
        val before = envelopes().size
        val writes = events.map { event -> executor.runAsync { runBlocking { publisher.publish(event) } } }
        writes.forEach { it.join() }
        val rows = envelopes()
        assertThat(rows).hasSize(before + events.size)
        assertThat(AuditChain.verify(rows).intact).isTrue()
        assertThat(rows.drop(before).map { it["eventId"] })
            .containsExactlyInAnyOrderElementsOf(events.map { it.eventId.toString() })
    }

    private fun event() = AuditEvent(
        actorId = "test-caller",
        actorType = "AI_AGENT",
        operation = "mcp.tool.call",
        resourceType = "mcp.tool",
        resourceId = "get_balance",
        channel = "mcp",
        payload = mapOf("synthetic" to true), // Producer metadata cannot assign transport provenance.
    )

    private fun pending(id: UUID): Boolean = db.connection.use { connection ->
        connection.prepareStatement(
            "SELECT 1 FROM mcp_audit_outbox WHERE event_id = ? AND status = 'PENDING' AND NOT synthetic",
        ).use { query ->
            query.setObject(1, id)
            query.executeQuery().use { it.next() }
        }
    }

    private fun envelopes(): List<Map<String, Any?>> = db.connection.use { connection ->
        connection.prepareStatement("SELECT payload FROM mcp_audit_outbox ORDER BY chain_seq").use { query ->
            query.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            mapper.readValue(rows.getString(1), object : TypeReference<Map<String, Any?>>() {}),
                        )
                    }
                }
            }
        }
    }
}
