// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.mcp.infrastructure.customer.CustomerCapabilities
import com.openbank.mcp.infrastructure.customer.CustomerGrant
import com.openbank.mcp.infrastructure.customer.DpopTestProofs
import com.openbank.mcp.infrastructure.customer.GrantKey
import com.openbank.mcp.infrastructure.customer.HostedPaymentProposalStatusReader
import com.openbank.mcp.infrastructure.customer.McpProposalStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.http.ContentType
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

/** Real MCP HTTP/CDI dispatch for one connection-bound DPoP caller; only the two Delegation ports are doubled. */
@QuarkusTest
@TestProfile(McpCustomerCombinedProposalIT.CombinedProfile::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpCustomerCombinedProposalIT {

    class CombinedProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            McpCustomerChannelIT.CustomerOn().configOverrides + mapOf(
                "mcp.customer.connection-binding.enabled" to "true",
                "mcp.customer.connection-binding.propose-enabled" to "true",
            )

        override fun testResources() = GatewayTls.resources

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(
            CustomerTokenSource::class.java,
            McpCustomerProposePaymentIT.Grants::class.java,
            McpCustomerProposePaymentIT.Store::class.java,
        )
    }

    private val key = DpopTestProofs.newKey()
    private val party = UUID.randomUUID()
    private val connection = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val subject = UUID.randomUUID().toString()
    private val grantKey by lazy { GrantKey(party, CLIENT, DpopTestProofs.jkt(key), connection) }

    @BeforeEach
    fun install() {
        McpCustomerProposePaymentIT.Store.calls.clear()
        McpCustomerProposePaymentIT.Store.refusal = null
        McpCustomerProposePaymentIT.Grants.answer = { emptyList() }
        TestPolicyDecisionPoint.customerQueries.clear()
        TestPolicyDecisionPoint.customerDeny = false
        TestPolicyDecisionPoint.customerOutage = false
        CustomerTokenSource.claims = mapOf(
            "iss" to DpopTestProofs.ISSUER,
            "sub" to subject,
            "aud" to "openbank-mcp-service",
            "azp" to CLIENT,
            "party_id" to party.toString(),
            "openbank_mcp_connection_id" to connection.toString(),
            "sid" to "combined-session",
            "cnf" to mapOf("jkt" to DpopTestProofs.jkt(key)),
        )
    }

    private fun grants(vararg capabilities: String) {
        McpCustomerProposePaymentIT.Grants.answer = { presented ->
            if (presented == grantKey) {
                listOf(CustomerGrant(GRANT, account, capabilities.toSet(), null))
            } else {
                emptyList()
            }
        }
    }

    private fun post(body: String) = GatewayTls.spec().contentType(ContentType.JSON)
        .header("Host", "mcp.test.example")
        .header("Authorization", "DPoP ${DpopTestProofs.ACCESS_TOKEN}")
        .header("DPoP", DpopTestProofs.proof(key))
        .body(body).post("/customer/mcp").then().statusCode(200)

    private fun call(tool: String, arguments: String) = post(
        """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""",
    )

    private fun propose(debtor: UUID = account) = call(
        "propose_payment",
        """{"debtorAccountId":"$debtor","creditorIban":"CZ6508000000192000145399",""" +
            """"creditorName":"Jan Novak","amount":"125.50","currency":"CZK",""" +
            """"clientRequestId":"req-combined-01"}""",
    )

    @Test
    fun `combined DPoP lists creates and reads one PENDING proposal under the same grant tuple`() {
        val statusReader = mockk<HostedPaymentProposalStatusReader>()
        every { statusReader.get(PROPOSAL, grantKey) } returns
            McpProposalStatus(PROPOSAL, "PENDING", OffsetDateTime.parse("2026-11-20T10:00:00Z"))
        QuarkusMock.installMockForType(statusReader, HostedPaymentProposalStatusReader::class.java)
        grants(CustomerCapabilities.READ_BALANCES, CustomerCapabilities.PROPOSE_PAYMENT)

        val tools = post(LIST).extract().jsonPath().getList<String>("result.tools.name")
        assertThat(tools).contains("propose_payment", "get_payment_proposal_status")
        propose().body("result.isError", equalTo(false))
            .body("result.content[0].text", containsString("PENDING"))
        val sent = McpCustomerProposePaymentIT.Store.calls.single().second
        assertThat(sent.partyId).isEqualTo(party)
        assertThat(sent.mcpClientId).isEqualTo(CLIENT)
        assertThat(sent.keyThumbprint).isEqualTo(DpopTestProofs.jkt(key))
        assertThat(sent.connectionId).isEqualTo(connection)
        assertThat(sent.debtorAccountId).isEqualTo(account)

        call("get_payment_proposal_status", """{"proposalId":"$PROPOSAL"}""")
            .body("result.isError", equalTo(false))
            .body("result.content[0].text", containsString("PENDING"))
            .body("result.content[0].text", containsString(PROPOSAL.toString()))
        verify(exactly = 1) { statusReader.get(PROPOSAL, grantKey) }

        for (tool in listOf("approve_payment", "execute_payment")) {
            call(tool, """{"proposalId":"$PROPOSAL"}""").body("result.isError", equalTo(true))
        }
        assertThat(McpCustomerProposePaymentIT.Store.calls).hasSize(1)
    }

    @Test
    fun `combined DPoP cannot propose from an unselected account`() {
        grants(CustomerCapabilities.READ_BALANCES, CustomerCapabilities.PROPOSE_PAYMENT)
        propose(UUID.randomUUID()).body("result.isError", equalTo(true))
        assertThat(McpCustomerProposePaymentIT.Store.calls).isEmpty()
    }

    @Test
    fun `combined DPoP cannot propose with a read-only account grant`() {
        grants(CustomerCapabilities.READ_BALANCES)
        propose().body("result.isError", equalTo(true))
        assertThat(McpCustomerProposePaymentIT.Store.calls).isEmpty()
    }

    private companion object {
        const val CLIENT = "mcp-local-test"
        const val LIST = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
        val GRANT: UUID = UUID.fromString("d7d7d7d7-0000-4000-8000-000000000001")
        val PROPOSAL: UUID = UUID.fromString("d7d7d7d7-0000-4000-8000-000000000002")
    }
}
