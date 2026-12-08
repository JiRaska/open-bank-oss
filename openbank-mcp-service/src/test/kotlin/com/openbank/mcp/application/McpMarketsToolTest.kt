// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.mcp.application.port.out.AccountReadPort
import com.openbank.mcp.application.port.out.ConsentContext
import com.openbank.mcp.application.port.out.MarketsReadPort
import com.openbank.mcp.application.port.out.PaymentConfirmationReadPort
import com.openbank.mcp.application.port.out.ProposalPort
import com.openbank.mcp.application.port.out.StatementReadPort
import com.openbank.mcp.infrastructure.read.StubMarketingReachPort
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * U7 step 2: the read-only `markets.*` tools. One test per tool proves the call reaches the port with
 * validated arguments and comes back through the shared shaping path (untrusted-data wrapping); the
 * rest prove the surface has no write: no approve/activate/revoke tool is registered, and unknown
 * arguments never reach the downstream request.
 */
class McpMarketsToolTest {

    private val mapper = ObjectMapper()
    private val calls = mutableListOf<Pair<String, Any>>()

    private val recordingMarkets = object : MarketsReadPort {
        override fun listGrants(filter: Map<String, String>): JsonNode {
            calls += "list" to filter
            return mapper.readTree("""{"items":[{"grantId":"$GRANT","hostCountry":"SK","state":"ACTIVE"}]}""")
        }
        override fun getGrant(grantId: String): JsonNode {
            calls += "get" to grantId
            return mapper.readTree(
                """{"grantId":"$grantId","hostCountry":"SK","state":"ACTIVE","evidenceRef":"synthetic evidence"}""",
            )
        }
        override fun simulateAdmission(request: JsonNode): JsonNode {
            calls += "simulate" to request
            return mapper.readTree(
                """{"wouldAdmit":true,"decision":"ADMIT_IF_SUBJECT_EVIDENCE","matchingGrantIds":["$GRANT"],
                   "candidates":[{"grantId":"$GRANT","checks":[{"check":"GRANT_APPROVED","outcome":"PASSED"}]}]}""",
            )
        }
    }

    private val registry = McpToolRegistry(
        accounts = REFUSING_ACCOUNTS,
        statements = REFUSING_STATEMENTS,
        paymentConfirmations = REFUSING_PAYMENT_CONFIRMATIONS,
        proposals = REFUSING_PROPOSALS,
        marketingReach = StubMarketingReachPort(mapper),
        masker = McpPiiMasker(mapper),
        mapper = mapper,
        markets = recordingMarkets,
    )

    private val ctx = ConsentContext(agentId = "agent:market-analyst", consentId = "", grantedAccounts = emptyList())

    @Test
    fun `markets_list_grants passes only the known filters to the port`() {
        val result = registry.call(
            "markets.list_grants",
            mapper.readTree("""{"hostCountry":"SK","state":"ACTIVE","limit":"10"}"""),
            ctx,
        )
        assertThat(result.isError).isFalse()
        assertThat(calls.single()).isEqualTo(
            "list" to mapOf("hostCountry" to "SK", "state" to "ACTIVE", "limit" to "10"),
        )
        assertThat(result.content.single().text).contains("\"items\"", "\"grantId\":\"$GRANT\"", "\"state\":\"ACTIVE\"")
        // Comes back through the shared shaping path: wrapped as untrusted data, like every other tool.
        assertThat(result.content.single().text).startsWith(McpUntrustedData.wrap("").substringBefore("\n"))
    }

    @Test
    fun `markets_get_grant requires a UUID grant id`() {
        val result = registry.call("markets.get_grant", mapper.readTree("""{"grantId":"$GRANT"}"""), ctx)
        assertThat(result.isError).isFalse()
        assertThat(calls.single()).isEqualTo("get" to GRANT)
        assertThat(result.content.single().text).contains("\"grantId\":\"$GRANT\"")
            .doesNotContain("evidenceRef", "synthetic evidence")

        assertThatThrownBy { registry.call("markets.get_grant", mapper.readTree("""{"grantId":"../x"}"""), ctx) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(calls).hasSize(1)
    }

    @Test
    fun `markets_simulate_admission builds the request from known fields only`() {
        val args = mapper.readTree(
            """{"bankId":"$GRANT","establishmentId":"$GRANT","hostCountry":"SK","mode":"FOS",
               "revisionId":"$GRANT","channel":"WEB","customerSegment":"RETAIL"}""",
        )
        val result = registry.call("markets.simulate_admission", args, ctx)
        assertThat(result.isError).isFalse()
        val sent = calls.single().second as JsonNode
        assertThat(sent.fieldNames().asSequence().toSet()).isEqualTo(
            setOf("bankId", "establishmentId", "hostCountry", "mode", "revisionId", "channel", "customerSegment"),
        )
        assertThat(result.content.single().text).contains("\"wouldAdmit\":true", "\"matchingGrantIds\":[\"$GRANT\"]")
    }

    @Test
    fun `an extra argument is refused before the port, so nothing can be smuggled downstream`() {
        assertThatThrownBy {
            registry.call("markets.list_grants", mapper.readTree("""{"state":"ACTIVE","approve":"true"}"""), ctx)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            registry.call("markets.simulate_admission", mapper.readTree("""{"hostCountry":"SK"}"""), ctx)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(calls).isEmpty()
    }

    @Test
    fun `the markets surface is exactly three read tools, each gated on its own capability`() {
        val markets = registry.capabilities.filterKeys { it.startsWith("markets.") }
        assertThat(markets).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "markets.list_grants" to "markets.list_grants",
                "markets.get_grant" to "markets.get_grant",
                "markets.simulate_admission" to "markets.simulate_admission",
            ),
        )
        assertThat(registry.tools.map { it.name }.filter { it.startsWith("markets.") })
            .containsExactlyInAnyOrderElementsOf(markets.keys)
        val writes = listOf("approve", "activate", "revoke", "publish", "sign", "write")
        assertThat(registry.capabilities.keys.filter { k -> k.startsWith("markets.") && writes.any { it in k } })
            .isEmpty()
        assertThat(registry.tools.filter { it.name.startsWith("markets.") }.map { it.domain }.toSet()).hasSize(1)
    }

    private companion object {
        const val GRANT = "0b7f2c1e-3d4a-4b5c-8d6e-7f8091a2b3c4"
        private val REFUSING_ACCOUNTS = object : AccountReadPort {
            override fun listAccounts(consentContext: ConsentContext) = fail()
            override fun getBalance(consentContext: ConsentContext, accountId: String) = fail()
            override fun listTransactions(consentContext: ConsentContext, accountId: String, limit: Int) = fail()
            override fun listConsents(consentContext: ConsentContext) = fail()
        }
        private val REFUSING_STATEMENTS = object : StatementReadPort {
            override fun getStatementSummary(
                consentContext: ConsentContext,
                accountId: String,
                currency: String?,
                legalSequence: Long?,
            ) = fail()
        }
        private val REFUSING_PAYMENT_CONFIRMATIONS = object : PaymentConfirmationReadPort {
            override fun getPaymentConfirmation(consentContext: ConsentContext, paymentId: String) = fail()
        }
        private val REFUSING_PROPOSALS = object : ProposalPort {
            override fun proposePayment(consentContext: ConsentContext, request: JsonNode) = fail()
        }
        private fun fail(): Nothing = throw AssertionError("a markets tool must not reach a consent-scoped port")
    }
}
