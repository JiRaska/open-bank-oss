// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.oauth

import com.openbank.mcp.infrastructure.oauth.HostedMcpDispatch.Outcome
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.util.UUID

class HostedMcpDispatchTest {
    @Test
    fun `active consent and read scope are required for discovery and calls`(): Unit = runBlocking {
        val mapper = ObjectMapper()
        val grant = PgHostedVendorGrants.Identity(Vendor.CHATGPT, UUID.randomUUID())
        val grants = mockk<HostedVendorGrants>()
        coEvery { grants.admit("active") } returns grant
        coEvery { grants.admit("revoked") } returns null
        val expired = PgHostedVendorGrants.Identity(Vendor.CHATGPT, UUID.randomUUID())
        coEvery { grants.admit("bank-expired") } returns expired
        val bankAccess = mockk<HostedBankAccess>()
        val bankTokens = mockk<HostedBankJwtVerifier.OwnedTokens>()
        every { bankTokens.access } returns "bank-access-fixture"
        coEvery { bankAccess.load(grant.vendor, grant.connectionId) } returns bankTokens
        coEvery { bankAccess.load(expired.vendor, expired.connectionId) } returns null
        var upstreamCalls = 0
        val upstream = HostedBankMcpUpstream { vendor, bankAccess, _, protocolVersion ->
            assertThat(protocolVersion).isEqualTo("2025-03-26")
            assertThat(vendor).isEqualTo(grant.vendor)
            assertThat(bankAccess).isEqualTo("bank-access-fixture")
            upstreamCalls++
            val body = mapper.readTree(
                """{"result":{"tools":[{"name":"list_accounts"},{"name":"get_balance"},{"name":"propose_payment"}]}}""",
            )
            HostedBankMcpUpstream.Reply(200, body)
        }
        val dispatch = HostedMcpDispatch(mapper, grants, bankAccess, upstream)
        val list = mapper.readTree("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        val forbidden = mapper.readTree(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"propose_payment"}}""",
        )
        assertThat(dispatch.dispatch("revoked", list)).isEqualTo(Outcome.Refused.INVALID_TOKEN)
        assertThat(dispatch.dispatch("bank-expired", list)).isEqualTo(Outcome.Refused.INVALID_TOKEN)
        assertThat(dispatch.dispatch("active", forbidden)).isEqualTo(Outcome.Refused.OUTSIDE_SCOPE)
        val resource = mapper.readTree("""{"jsonrpc":"2.0","id":"discovery","method":"resources/list"}""")
        assertThat(dispatch.dispatch("revoked", resource)).isEqualTo(Outcome.Refused.INVALID_TOKEN)
        val unsupported = dispatch.dispatch("active", resource) as Outcome.Unsupported
        assertThat(unsupported.id.textValue()).isEqualTo("discovery")
        val invalidId = mapper.readTree("""{"jsonrpc":"2.0","id":{},"method":"resources/list"}""")
        assertThat(dispatch.dispatch("active", invalidId)).isEqualTo(Outcome.Refused.INVALID_REQUEST)
        val invalidParams = mapper.readTree("""{"jsonrpc":"2.0","id":1,"method":"resources/list","params":"invalid"}""")
        assertThat(dispatch.dispatch("active", invalidParams)).isEqualTo(Outcome.Refused.INVALID_REQUEST)
        val notification = mapper.readTree("""{"jsonrpc":"2.0","method":"notifications/cancelled"}""")
        assertThat(dispatch.dispatch("active", notification)).isEqualTo(Outcome.NotificationAccepted)
        assertThat(upstreamCalls).isZero()

        val response = dispatch.dispatch("active", list, "2025-03-26") as Outcome.Forwarded
        val names = response.reply.body!!.path("result").path("tools").values().map { it.path("name").textValue() }
        assertThat(names).containsExactly("list_accounts", "get_balance")
        assertThat(upstreamCalls).isEqualTo(1)

        val enhanced = PgHostedVendorGrants.Identity(
            grant.vendor,
            grant.connectionId,
            scope = HostedOAuthAdmission.Scope.BALANCE_AND_PROPOSAL,
        )
        coEvery { grants.admit("enhanced") } returns enhanced
        val withProposals = HostedMcpDispatch(mapper, grants, bankAccess, upstream, proposalsEnabled = true)
        val authorised = withProposals.dispatch("enhanced", list, "2025-03-26") as Outcome.Forwarded
        assertPackageTools(mapper, names, authorised.reply.body!!.path("result").path("tools"))
    }

    private fun assertPackageTools(mapper: ObjectMapper, names: List<String>, descriptors: JsonNode) {
        val listing = Path.of("../integrations/assistant-plugins/listing.json")
        val profile = mapper.readTree(listing.toFile()).at("/server/chatgptHosted")
        val readTools = profile["tools"].values().map { it.asText() }
        val proposalTools = profile["proposalTools"].values().map { it.asText() }
        assertThat(names).containsExactlyInAnyOrderElementsOf(readTools)
        assertThat(descriptors.values().map { it.path("name").asText() })
            .containsExactlyInAnyOrderElementsOf(readTools + proposalTools)
        val proposal = descriptors.single { it.path("name").asText() == "propose_payment" }
        assertThat(proposal.at("/securitySchemes/0/scopes").values().map { it.asText() })
            .containsExactly("mcp:balance:read", "mcp:payment:propose")
    }

    @Test
    fun `proposal forwarding and visibility require both active scope and local feature`(): Unit = runBlocking {
        val mapper = ObjectMapper()
        val vendor = Vendor.CHATGPT
        val enhanced = PgHostedVendorGrants.Identity(
            vendor,
            UUID.randomUUID(),
            scope = HostedOAuthAdmission.Scope.BALANCE_AND_PROPOSAL,
        )
        val grants = mockk<HostedVendorGrants>()
        coEvery { grants.admit("read") } returns PgHostedVendorGrants.Identity(vendor, UUID.randomUUID())
        coEvery { grants.admit("enhanced") } returns enhanced
        val bankAccess = mockk<HostedBankAccess>()
        val tokens = mockk<HostedBankJwtVerifier.OwnedTokens>()
        every { tokens.access } returns "bank-access-fixture"
        coEvery { bankAccess.load(vendor, any()) } returns tokens
        val calls = mutableListOf<String>()
        val upstream = HostedBankMcpUpstream { _, _, request, _ ->
            calls += request.path("method").asText()
            val data = """
                {"result":{"tools":[{"name":"get_balance"},{"name":"propose_payment"},{"name":"execute_payment"},
                  {"name":"get_payment_proposal_status","annotations":{"title":"Draft status"}}]}}
            """.trimIndent()
            HostedBankMcpUpstream.Reply(200, mapper.readTree(data))
        }
        val disabled = HostedMcpDispatch(mapper, grants, bankAccess, upstream)
        val enabled = HostedMcpDispatch(mapper, grants, bankAccess, upstream, proposalsEnabled = true)
        val propose = mapper.readTree(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"propose_payment"}}""",
        )
        val status = mapper.readTree(
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_payment_proposal_status"}}""",
        )
        assertThat(disabled.dispatch("enhanced", propose)).isEqualTo(Outcome.Refused.OUTSIDE_SCOPE)
        assertThat(disabled.dispatch("enhanced", status)).isEqualTo(Outcome.Refused.OUTSIDE_SCOPE)
        assertThat(enabled.dispatch("read", status)).isEqualTo(Outcome.Refused.OUTSIDE_SCOPE)
        assertThat(enabled.dispatch("read", propose)).isInstanceOf(Outcome.ProposalScopeRequired::class.java)
        assertThat(calls).isEmpty()
        assertThat(enabled.dispatch("enhanced", propose)).isInstanceOf(Outcome.Forwarded::class.java)
        assertThat(enabled.dispatch("enhanced", status)).isInstanceOf(Outcome.Forwarded::class.java)
        val list = mapper.readTree("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        val projected = enabled.dispatch("enhanced", list) as Outcome.Forwarded
        val tools = projected.reply.body!!.path("result").path("tools")
        assertThat(tools.values().map { it.path("name").asText() })
            .containsExactly("get_balance", "get_payment_proposal_status", "propose_payment")
        assertThat(tools[1].path("annotations").path("readOnlyHint").booleanValue()).isTrue()
        assertThat(tools[1].path("annotations").path("title").asText()).isEqualTo("Draft status")
        val disabledCatalogue = disabled.dispatch("enhanced", list) as Outcome.Forwarded
        val disabledTools = disabledCatalogue.reply.body!!.path("result").path("tools")
        assertThat(disabledTools.values().map { it.path("name").asText() }).containsExactly("get_balance")
        val readCatalogue = enabled.dispatch("read", list) as Outcome.Forwarded
        val readTools = readCatalogue.reply.body!!.path("result").path("tools")
        assertThat(readTools.values().map { it.path("name").asText() })
            .containsExactly("get_balance", "propose_payment")
        val readOffer = readTools.last()
        assertThat(readOffer.path("inputSchema").path("properties").has("debtorAccountId")).isTrue()
        assertThat(readOffer.path("securitySchemes")).isEqualTo(readOffer.path("_meta").path("securitySchemes"))
        assertThat(readOffer.path("securitySchemes")[0].path("scopes").values().map { it.asText() })
            .containsExactly("mcp:balance:read", "mcp:payment:propose")
    }

    @Test
    fun `only hosted ChatGPT proposal tools drop valid platform routing metadata`(): Unit = runBlocking {
        val mapper = ObjectMapper()
        val grant = PgHostedVendorGrants.Identity(
            Vendor.CHATGPT,
            UUID.randomUUID(),
            scope = HostedOAuthAdmission.Scope.BALANCE_AND_PROPOSAL,
        )
        val claude = PgHostedVendorGrants.Identity(Vendor.CLAUDE, grant.connectionId, scope = grant.scope)
        val grants = mockk<HostedVendorGrants>()
        coEvery { grants.admit("chatgpt") } returns grant
        coEvery { grants.admit("claude") } returns claude
        val bankAccess = mockk<HostedBankAccess>()
        val tokens = mockk<HostedBankJwtVerifier.OwnedTokens>()
        every { tokens.access } returns "bank-access-fixture"
        coEvery { bankAccess.load(any(), grant.connectionId) } returns tokens
        val calls = mutableListOf<JsonNode>()
        val upstream = HostedBankMcpUpstream { _, _, request, _ ->
            calls.add(request)
            HostedBankMcpUpstream.Reply(200, null)
        }
        val dispatch = HostedMcpDispatch(mapper, grants, bankAccess, upstream, proposalsEnabled = true)
        val proposal = proposalRequest(mapper, "propose_payment", "\"test-link\"")
        val expected = mapper.readTree("""{"amount":"1.00","unknownBusinessField":"left for the bank"}""")
        dispatch.dispatch("chatgpt", proposal)
        assertThat(calls.single().path("params").path("arguments")).isEqualTo(expected)
        assertThat(proposal.path("params").path("arguments").has("link_id")).isTrue()
        val status = mapper.readTree(
            """
            {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_payment_proposal_status",
              "arguments":{"proposalId":"00000000-0000-4000-8000-000000000001","link_id":"test-link"}}}
            """.trimIndent(),
        )
        dispatch.dispatch("chatgpt", status)
        assertThat(calls.last().path("params").path("arguments")).isEqualTo(
            mapper.readTree("""{"proposalId":"00000000-0000-4000-8000-000000000001"}"""),
        )
        assertThat(status.path("params").path("arguments").has("link_id")).isTrue()

        dispatch.dispatch("claude", proposal)
        dispatch.dispatch("claude", status)
        val read = proposalRequest(mapper, "get_balance", "\"test-link\"")
        dispatch.dispatch("chatgpt", read)
        assertThat(calls.drop(2)).containsExactly(proposal, status, read)

        for (invalid in listOf("null", "42", "{}", "\" \"", "\"\\u0000\"", "\"${"x".repeat(257)}\"")) {
            for (tool in listOf("propose_payment", "get_payment_proposal_status")) {
                val request = proposalRequest(mapper, tool, invalid)
                assertThat(dispatch.dispatch("chatgpt", request)).isEqualTo(Outcome.Refused.INVALID_REQUEST)
            }
        }
        assertThat(calls).hasSize(5)
    }

    private fun proposalRequest(mapper: ObjectMapper, tool: String, linkIdJson: String): JsonNode = mapper.readTree(
        """
        {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
          "name":"$tool","arguments":{"amount":"1.00","unknownBusinessField":"left for the bank","link_id":$linkIdJson}
        }}
        """.trimIndent(),
    )

    @Test
    fun `hosted initialization advertises only tools and accepts a notification without an entity`(): Unit =
        runBlocking {
            val mapper = ObjectMapper()
            val grant = PgHostedVendorGrants.Identity(Vendor.CHATGPT, UUID.randomUUID())
            val grants = mockk<HostedVendorGrants>()
            coEvery { grants.admit("active") } returns grant
            val bankAccess = mockk<HostedBankAccess>()
            val tokens = mockk<HostedBankJwtVerifier.OwnedTokens>()
            every { tokens.access } returns "bank-access-fixture"
            coEvery { bankAccess.load(grant.vendor, grant.connectionId) } returns tokens
            val bankInitialize = mapper.readTree(
                """
            {"jsonrpc":"2.0","id":1,"result":{
              "protocolVersion":"2025-03-26","capabilities":{"tools":{},"resources":{},"prompts":{}},
              "serverInfo":{"name":"OpenBank","version":"fixture"}
            }}
                """.trimIndent(),
            )
            val upstream = HostedBankMcpUpstream { _, _, request, _ ->
                when (request.path("method").textValue()) {
                    "initialize" -> HostedBankMcpUpstream.Reply(200, bankInitialize)
                    "notifications/initialized" -> HostedBankMcpUpstream.Reply(204, null)
                    else -> error("unexpected bank call")
                }
            }
            val dispatch = HostedMcpDispatch(mapper, grants, bankAccess, upstream)
            val initialize = mapper.readTree("""{"jsonrpc":"2.0","id":1,"method":"initialize"}""")
            val reply = (dispatch.dispatch("active", initialize) as Outcome.Forwarded).reply.body!!
            assertThat(
                reply.path("result").path("capabilities").properties().map { it.key }.asSequence().toList(),
            ).containsExactly("tools")
            assertThat(bankInitialize.path("result").path("capabilities").has("resources")).isTrue()
            val notification = mapper.readTree("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            assertThat(dispatch.dispatch("active", notification)).isEqualTo(Outcome.NotificationAccepted)
        }
}
