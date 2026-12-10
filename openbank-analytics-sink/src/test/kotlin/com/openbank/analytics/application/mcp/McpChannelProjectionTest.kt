// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.format.DateTimeParseException

class McpChannelProjectionTest {
    private val mapper = ObjectMapper().registerModule(JavaTimeModule())
    private val now = Instant.parse("2026-12-01T10:00:00Z")

    private fun fact(): ObjectNode = mapper.readTree(
        """{"schemaVersion":1,"eventId":"0193a6f0-0000-7000-8000-000000000001",
        "occurredAt":"2026-12-01T09:59:59Z","channel":"customer","clientId":"acme",
        "partyId":"7f9c2ba4-e88f-4c1a-9c55-3b0f1d2e4a61","tool":"accounts.list",
        "capability":"accounts:read","outcome":"SUCCESS","reason":null,"latencyMs":3,
        "responseBytes":42,"synthetic":false}""",
    ) as ObjectNode

    private fun row(node: ObjectNode = fact()) = McpChannelProjection.toolCall(node, "r", false, now)

    @Test
    fun `the exact thirteen-field v1 fact maps without invented fields`() {
        val row = row()
        assertThat(row.eventId.toString()).isEqualTo("0193a6f0-0000-7000-8000-000000000001")
        assertThat(row.occurredAt).isEqualTo(Instant.parse("2026-12-01T09:59:59Z"))
        assertThat(row.ingestedAt).isEqualTo(now)
        assertThat(listOf(row.decision, row.outcome, row.rejectLayer, row.rejectReason))
            .containsExactly("allow", "success", "none", "none")
        assertThat(row.latencyMs).isEqualTo(3)
        assertThat(row.responseBytes).isEqualTo(42)
        val serialized = mapper.readTree(mapper.writeValueAsString(row))
        assertThat(serialized.fieldNames().asSequence().toSet()).containsExactlyInAnyOrder(
            "eventId", "occurredAt", "ingestedAt", "clientId", "partyRef", "tool", "capability",
            "decision", "outcome", "rejectLayer", "rejectReason", "latencyMs", "responseBytes",
            "synthetic", "schemaVersion",
        )
        listOf("pageCount", "windowDays", "arguments", "response").forEach {
            assertThat(serialized.has(it)).isFalse()
        }
    }

    @Test
    fun `denial decision and layer are derived only from v1 outcome and reason`() {
        val denied = fact().put("outcome", "DENIED").put("reason", "NO_PARTY")
        assertThat(listOf(row(denied).decision, row(denied).rejectLayer, row(denied).rejectReason))
            .containsExactly("deny", "grant", "no_party")
        val unavailable = fact().put("outcome", "UNAVAILABLE").put("reason", "GRANT_LOOKUP_UNAVAILABLE")
        assertThat(listOf(row(unavailable).decision, row(unavailable).rejectLayer)).containsExactly("deny", "grant")
        val downstream = fact().put("outcome", "DOWNSTREAM_REJECTED").put("reason", "DOWNSTREAM_REJECTED")
        assertThat(row(downstream).rejectLayer).isEqualTo("downstream")
    }

    @Test
    fun `missing additional legacy and content fields are rejected rather than folded`() {
        val missing = fact().also { it.remove("eventId") }
        assertThatThrownBy { row(missing) }.isInstanceOf(IllegalArgumentException::class.java)
        listOf("decision", "rejectLayer", "pageCount", "windowDays", "arguments", "response").forEach { field ->
            val extra = fact().put(field, "not-in-v1")
            assertThatThrownBy { row(extra) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `version channel UUID instant enums numbers and boolean are strictly validated`() {
        val invalid = listOf(
            fact().put("schemaVersion", 2),
            fact().put("channel", "backoffice"),
            fact().put("eventId", "missing"),
            fact().put("outcome", "ERROR"),
            fact().put("reason", "FREE_TEXT"),
            fact().put("latencyMs", -1),
            fact().put("responseBytes", -1),
            fact().put("synthetic", "false"),
        )
        invalid.forEach { assertThatThrownBy { row(it) }.isInstanceOf(IllegalArgumentException::class.java) }
        assertThatThrownBy { row(fact().put("occurredAt", "yesterday")) }
            .isInstanceOf(DateTimeParseException::class.java)
    }

    @Test
    fun `synthetic body taint cannot be cancelled by a clean transport header`() {
        assertThat(row(fact().put("synthetic", true)).synthetic).isTrue()
    }

    @Test
    fun `every party key is recognised and none survives the bronze allowlist`() {
        McpChannelProjection.PARTY_KEYS.forEach { key ->
            val node = mapper.readTree("""{"$key":"p-1","grantId":"g","eventType":"McpClientGrantActivated"}""")
            assertThat(McpChannelProjection.rawPartyId(node)).isEqualTo("p-1")
            val body = McpChannelProjection.minimisedBody(McpChannel.CONNECTION_EVENTS, node, null)
            assertThat(body.has(key)).isFalse()
            assertThat(body["partyRef"].isNull).isTrue()
            assertThat(body["aggregateId"].asText()).isEqualTo("g")
        }
    }

    @Test
    fun `proposal and lifecycle bodies drop instruction resource and token join fields`() {
        val proposal = McpChannelProjection.minimisedBody(
            McpChannel.PROPOSAL_EVENTS,
            mapper.readTree(
                """{"eventType":"PaymentProposalCreated","aggregateId":"p","partyId":"raw","amount":"12.00",
                "payloadSha256":"hash","executedPaymentId":"payment","resourceId":"account","currency":"CZK"}""",
            ),
            "ref",
        )
        assertThat(proposal.has("currency")).isTrue()
        assertThat(proposal.has("partyRef")).isTrue()
        listOf("partyId", "amount", "payloadSha256", "executedPaymentId", "resourceId").forEach {
            assertThat(proposal.has(it)).isFalse()
        }

        fun type(event: String) = McpChannelProjection.minimisedBody(
            McpChannel.CONNECTION_EVENTS,
            mapper.readTree("""{"eventType":"$event","resourceId":"account","token":"secret"}"""),
            "r",
        )
        assertThat(type("McpClientSuspended")["aggregateType"].asText()).isEqualTo("MCP_CLIENT")
        val grant = type("McpClientGrantActivated")
        assertThat(grant["aggregateType"].asText()).isEqualTo("MCP_CONNECTION")
        assertThat(grant.has("resourceId")).isFalse()
        assertThat(grant.has("token")).isFalse()
    }
}
