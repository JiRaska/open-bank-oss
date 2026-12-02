// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Cardinality and size bounds of `silver_mcp_tool_calls`: every string column is a closed set or a
 * bounded slug, and every number is clamped. Without these a single hostile producer value becomes
 * a new LowCardinality dictionary entry per row, or a 2^63 latency that poisons every p95.
 */
class McpChannelProjectionTest {

    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-12-01T10:00:00Z")

    private fun row(json: String) = McpChannelProjection.toolCall(mapper.readTree(json), "r", false, now)

    @Test
    fun `values outside the closed sets fold to other, never pass through`() {
        val r = row(
            """{"decision":"ALLOW; DROP TABLE","outcome":"weird","rejectLayer":"made_up","rejectReason":"free text here",
               "tool":"Robert'); --","clientId":"${"x".repeat(200)}"}""",
        )
        assertThat(r.decision).isEqualTo("other")
        assertThat(r.outcome).isEqualTo("other")
        assertThat(r.rejectLayer).isEqualTo("other")
        assertThat(r.rejectReason).isEqualTo("other")
        assertThat(r.tool).isEqualTo("other")
        assertThat(r.clientId).isEqualTo("other")
    }

    @Test
    fun `absent reject fields are none and known ones pass`() {
        val r =
            row(
                """{"decision":"deny","outcome":"rejected","rejectLayer":"throttle","rejectReason":"party_daily","tool":"accounts.list"}""",
            )
        assertThat(listOf(r.decision, r.outcome, r.rejectLayer, r.rejectReason, r.tool))
            .containsExactly("deny", "rejected", "throttle", "party_daily", "accounts.list")
        assertThat(row("{}").rejectLayer).isEqualTo("none")
    }

    @Test
    fun `numbers are clamped to the column ranges`() {
        val r = row("""{"latencyMs":9223372036854775807,"responseBytes":-5,"pageCount":99999999,"windowDays":99999}""")
        assertThat(r.latencyMs).isEqualTo(600_000)
        assertThat(r.responseBytes).isZero()
        assertThat(r.pageCount).isEqualTo(10_000).isLessThanOrEqualTo(UShort.MAX_VALUE.toLong())
        assertThat(r.windowDays).isEqualTo(3_660)
    }

    @Test
    fun `the closed sets themselves stay small`() {
        // The label budget of ADR-0384 D1, restated for the warehouse dictionary.
        assertThat(McpChannelProjection.REJECT_LAYERS.size + McpChannelProjection.REJECT_REASONS.size).isLessThan(40)
    }

    @Test
    fun `every party key is recognised and none survives the allowlist`() {
        McpChannelProjection.PARTY_KEYS.forEach { k ->
            val node = mapper.readTree("""{"$k":"p-1","grantId":"g","eventType":"McpClientGrantActivated"}""")
            assertThat(McpChannelProjection.rawPartyId(node)).isEqualTo("p-1")
            val body = McpChannelProjection.minimisedBody(McpChannel.CONNECTION_EVENTS, node, null)
            assertThat(body.has(k)).isFalse()
            assertThat(body["partyRef"].isNull).isTrue()
            assertThat(body["aggregateId"].asText()).isEqualTo("g")
        }
    }

    @Test
    fun `client suspension events file under MCP_CLIENT, connections under MCP_CONNECTION`() {
        fun type(e: String) = McpChannelProjection.minimisedBody(
            McpChannel.CONNECTION_EVENTS,
            mapper.readTree("""{"eventType":"$e"}"""),
            "r",
        )["aggregateType"].asText()
        assertThat(type("McpClientSuspended")).isEqualTo("MCP_CLIENT")
        assertThat(type("McpClientGrantRevoked")).isEqualTo("MCP_CONNECTION")
    }
}

/** The published producer contracts (#17985 ToolCallFactV1, #17995 lifecycle v1) map as intended. */
class McpChannelContractShapeTest {
    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-12-01T10:00:00Z")

    @Test
    fun `a ToolCallFactV1 denial derives decision and layer from outcome and reason`() {
        val r = McpChannelProjection.toolCall(
            mapper.readTree(
                """{"schemaVersion":1,"channel":"customer","clientId":"acme","partyId":"p","tool":"accounts.list",
                   "capability":"accounts:read","outcome":"DENIED","reason":"NO_PARTY","latencyMs":3,"responseBytes":0,
                   "synthetic":true}""",
            ),
            "r",
            false,
            now,
        )
        assertThat(
            listOf(r.outcome, r.decision, r.rejectReason, r.rejectLayer),
        ).containsExactly("denied", "deny", "no_party", "grant")
        // Fail-to-real: the fact's own taint is honoured even without the transport header.
        assertThat(r.synthetic).isTrue()
    }

    @Test
    fun `a ToolCallFactV1 success with a null reason is allow, no layer`() {
        val r = McpChannelProjection.toolCall(
            mapper.readTree("""{"outcome":"SUCCESS","reason":null}"""),
            "r",
            false,
            now,
        )
        assertThat(listOf(r.decision, r.rejectLayer, r.rejectReason)).containsExactly("allow", "none", "none")
    }

    @Test
    fun `grant events are connections even though their type starts with McpClient, and resourceId is dropped`() {
        val grant = McpChannelProjection.minimisedBody(
            McpChannel.CONNECTION_EVENTS,
            mapper.readTree(
                """{"eventType":"McpClientGrantActivated","aggregateType":"McpClientGrant","aggregateId":"g",
                   "grantorPartyId":"p","clientId":"acme","resourceType":"ACCOUNT","resourceId":"acc-1","jktRef":"j"}""",
            ),
            "r",
        )
        assertThat(grant["aggregateType"].asText()).isEqualTo("MCP_CONNECTION")
        assertThat(grant.has("resourceId")).isFalse()
        assertThat(grant.has("grantorPartyId")).isFalse()
        val client = McpChannelProjection.minimisedBody(
            McpChannel.CONNECTION_EVENTS,
            mapper.readTree(
                """{"eventType":"McpClientSuspended","aggregateType":"McpClient","aggregateId":"c","clientId":"acme"}""",
            ),
            null,
        )
        assertThat(client["aggregateType"].asText()).isEqualTo("MCP_CLIENT")
    }
}
