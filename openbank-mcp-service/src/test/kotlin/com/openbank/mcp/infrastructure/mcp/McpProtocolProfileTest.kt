// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.mcp

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.mcp.infrastructure.mcp.McpProtocolProfile.LEGACY
import com.openbank.mcp.infrastructure.mcp.McpProtocolProfile.Resolution
import com.openbank.mcp.infrastructure.mcp.McpProtocolProfile.STATELESS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Optional

/** #16629: how a request's protocol revision is chosen, and the transport guard beside it. */
class McpProtocolProfileTest {

    private val mapper = jacksonObjectMapper()

    private fun body(json: String) = mapper.readTree(json)

    @Test
    fun `the header wins, then params _meta, then initialize negotiation, else legacy`() {
        val init2026 =
            body("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2026-07-28"}}""")
        assertThat(McpProtocolProfile.resolve("2025-06-18", init2026)).isEqualTo(Resolution.Supported(LEGACY))
        assertThat(McpProtocolProfile.resolve(null, init2026)).isEqualTo(Resolution.Supported(STATELESS))
        val meta =
            body("""{"jsonrpc":"2.0","id":1,"method":"ping","params":{"_meta":{"protocolVersion":"2026-07-28"}}}""")
        assertThat(McpProtocolProfile.resolve(null, meta)).isEqualTo(Resolution.Supported(STATELESS))
        assertThat(McpProtocolProfile.resolve(" ", body("""{"method":"ping"}""")))
            .isEqualTo(Resolution.Supported(LEGACY))
    }

    @Test
    fun `a named but unsupported revision is refused, never downgraded`() {
        assertThat(McpProtocolProfile.resolve("1999-01-01", body("{}"))).isEqualTo(Resolution.Unsupported)
        val meta = body("""{"params":{"_meta":{"protocolVersion":"2030-01-01"}}}""")
        assertThat(McpProtocolProfile.resolve(null, meta)).isEqualTo(Resolution.Unsupported)
    }

    @Test
    fun `negotiation echoes a supported proposal and otherwise picks the closest older or the newest`() {
        assertThat(McpProtocolProfile.negotiate("2025-06-18")).isEqualTo(LEGACY)
        assertThat(McpProtocolProfile.negotiate("2026-07-28")).isEqualTo(STATELESS)
        assertThat(McpProtocolProfile.negotiate("2026-01-01")).isEqualTo(LEGACY)
        assertThat(McpProtocolProfile.negotiate("2027-01-01")).isEqualTo(STATELESS)
        assertThat(McpProtocolProfile.negotiate("2024-01-01")).isEqualTo(STATELESS)
        assertThat(McpProtocolProfile.negotiate("junk")).isEqualTo(STATELESS)
    }

    @Test
    fun `only the stateless revision validates the envelope`() {
        val bad = body("""{"id":null,"method":"ping"}""")
        assertThat(LEGACY.envelopeRejection(bad)).isNull()
        assertThat(STATELESS.envelopeRejection(bad)).isEqualTo(-32600)
        assertThat(STATELESS.envelopeRejection(body("""{"jsonrpc":"2.0","id":"a","method":"ping"}"""))).isNull()
    }

    @Test
    fun `LEGACY refuses only an id of a type JSON-RPC does not allow`() {
        listOf(
            """{"id":{"x":1},"method":"ping"}""",
            """{"id":[1],"method":"ping"}""",
            """{"id":true,"method":"ping"}""",
        )
            .forEach { assertThat(LEGACY.envelopeRejection(body(it))).`as`(it).isEqualTo(-32600) }
        listOf("""{"id":"a","method":"ping"}""", """{"id":7,"method":"ping"}""", """{"id":null,"method":"ping"}""")
            .forEach { assertThat(LEGACY.envelopeRejection(body(it))).`as`(it).isNull() }
    }

    @Test
    fun `a blank allow-list entry never admits a blank Origin`() {
        val withBlank = McpOriginFilter(Optional.of(listOf("https://app.test.example", "", "  ")))
        assertThat(withBlank.refuses("/mcp", "")).isTrue()
        assertThat(withBlank.refuses("/mcp", " ")).isTrue()
        assertThat(withBlank.refuses("/mcp", "https://app.test.example")).isFalse()
    }

    @Test
    fun `the Origin guard refuses a present non-allow-listed Origin on MCP roots only`() {
        val none = McpOriginFilter(Optional.empty())
        assertThat(none.refuses("/mcp", "https://evil.example")).isTrue()
        assertThat(none.refuses("/customer/mcp/", "https://evil.example")).isTrue()
        assertThat(none.refuses("/mcp", null)).isFalse()
        assertThat(none.refuses("/q/health", "https://evil.example")).isFalse()
        val some = McpOriginFilter(Optional.of(listOf("https://ok.example")))
        assertThat(some.refuses("/mcp", "https://ok.example")).isFalse()
        assertThat(some.refuses("/mcp", "https://ok.example.evil")).isTrue()
    }
}
