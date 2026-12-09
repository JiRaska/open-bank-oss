// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.customer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.mcp.application.McpPiiMasker
import com.openbank.mcp.application.McpUntrustedData
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.NotFoundException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0383 D6 on the customer channel: `propose_payment` is offered and reaches the store only for
 * the debtor account a grant carrying ACCOUNT_PROPOSE_PAYMENT covers, after the PDP; never on a
 * read capability, never on a PDP deny, and never exchanging the customer's token.
 */
class CustomerProposePaymentToolTest {
    private val mapper = ObjectMapper()
    private val exchange: CustomerTokenExchange = mockk()
    private val downstream: CustomerDownstream = mockk()
    private val store: PaymentProposalStore = mockk()
    private val queries = mutableListOf<AuthzQuery>()
    private var verdict: () -> AuthzDecision = { AuthzDecision(allow = true) }
    private val pdp = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision {
            queries += query
            return verdict()
        }
    }
    private val tools = CustomerReadTools(
        pdp,
        exchange,
        downstream,
        McpPiiMasker(mapper),
        mapper,
        CustomerPaymentProposer(store, mapper),
        boundBalance = null,
        boundProposalEnabled = false,
    )
    private val account = UUID.randomUUID()
    private val key = GrantKey(UUID.randomUUID(), "mcp-local-test", "0".repeat(43))
    private val caller = CustomerReadTools.Caller("c0ffee00", "customer-token", "mcp-local-test", key, "sid-1")

    private fun grant(vararg caps: String, accountId: UUID = account) =
        CustomerGrant(UUID.randomUUID(), accountId, caps.toSet(), null)

    private fun args(debtor: UUID = account): JsonNode = mapper.valueToTree(
        mapOf(
            "debtorAccountId" to debtor.toString(),
            "creditorIban" to "CZ6508000000192000145399",
            "creditorName" to "Jan Novak",
            "amount" to "10.00",
            "currency" to "CZK",
            "clientRequestId" to "req-00000001",
        ),
    )

    private fun call(
        grants: List<CustomerGrant>,
        arguments: JsonNode = args(),
        who: CustomerReadTools.Caller = caller,
    ) = tools.call(CustomerReadTools.PROPOSE_PAYMENT, arguments, who, grants)

    private fun pending() = McpProposalReceipt(UUID.randomUUID(), "PENDING", false, "2026-11-20T10:00:00Z", "s")

    private val statusReader: HostedPaymentProposalStatusReader = mockk()
    private val statusTools = CustomerReadTools(
        pdp,
        exchange,
        downstream,
        McpPiiMasker(mapper),
        mapper,
        CustomerPaymentProposer(store, mapper),
        boundBalance = null,
        boundProposalEnabled = true,
        proposalStatus = statusReader,
    )
    private val hostedKey = GrantKey(key.partyId, "mcp-bank-hosted-chatgpt", null, UUID.randomUUID())
    private val hostedCaller = caller.copy(clientId = hostedKey.clientId, grantKey = hostedKey, sessionId = null)
    private val combinedKey = key.copy(connectionId = UUID.randomUUID())
    private val combinedCaller = caller.copy(grantKey = combinedKey)
    private val proposalId = UUID.randomUUID()
    private val statusArgs = mapper.createObjectNode().put("proposalId", proposalId.toString())
    private val statusTool = CustomerReadTools.GET_PAYMENT_PROPOSAL_STATUS

    @Test
    fun `status is listed for hosted and combined DPoP connections with a proposal grant`() {
        val propose = listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT))
        val readOnly = listOf(grant(CustomerCapabilities.READ_BALANCES))
        assertThat(statusTools.list(propose, connectionBound = true, hosted = true).map { it.name })
            .contains(statusTool)
        assertThat(statusTools.list(propose, connectionBound = true).map { it.name }).contains(statusTool)
        assertThat(statusTools.list(propose).map { it.name }).doesNotContain(statusTool)
        assertThat(statusTools.list(readOnly, connectionBound = true, hosted = true).map { it.name })
            .doesNotContain(statusTool)
        assertThat(statusTools.list(readOnly, connectionBound = true).map { it.name }).doesNotContain(statusTool)
        assertThat(statusTools.call(statusTool, statusArgs, caller, propose))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        assertThat(statusTools.call(statusTool, statusArgs, hostedCaller, readOnly))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        assertThat(statusTools.call(statusTool, statusArgs, combinedCaller, readOnly))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        val injectedParty = statusArgs.deepCopy().put("partyId", UUID.randomUUID().toString())
        assertThat(statusTools.call(statusTool, injectedParty, combinedCaller, propose))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { statusReader.get(any(), any()) }
        assertThat(queries).isEmpty()
    }

    @Test
    fun `status reads only through the verified grant key and reports the bank state`() {
        val expiry = OffsetDateTime.parse("2026-11-20T10:00:00Z")
        every { statusReader.get(proposalId, hostedKey) } returns
            McpProposalStatus(proposalId, "EXECUTION_FAILED", expiry)
        val result = statusTools.call(
            statusTool,
            statusArgs,
            hostedCaller,
            listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)),
        ) as CustomerReadTools.Outcome.Allowed
        assertThat(result.result.content.single().text).contains("EXECUTION_FAILED", proposalId.toString())
        assertThat(queries.single().action).isEqualTo("query.payment_proposal.readonly")
        verify(exactly = 0) { store.createHosted(any(), any()) }
    }

    @Test
    fun `combined DPoP status reads through the exact verified connection and key`() {
        val expiry = OffsetDateTime.parse("2026-11-20T10:00:00Z")
        every { statusReader.get(proposalId, combinedKey) } returns
            McpProposalStatus(proposalId, "PENDING", expiry)
        val result = statusTools.call(
            statusTool,
            statusArgs,
            combinedCaller,
            listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)),
        ) as CustomerReadTools.Outcome.Allowed
        assertThat(result.result.content.single().text).contains("PENDING", proposalId.toString())
        verify(exactly = 1) { statusReader.get(proposalId, combinedKey) }
        assertThat(queries.single().action).isEqualTo("query.payment_proposal.readonly")
    }

    @Test
    fun `missing proposal status is refused and upstream cannot substitute another proposal id`() {
        val grants = listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT))
        every { statusReader.get(proposalId, hostedKey) } throws NotFoundException()
        val missing = statusTools.call(
            statusTool,
            statusArgs,
            hostedCaller,
            grants,
        ) as CustomerReadTools.Outcome.Refused
        assertThat(missing.unavailable).isFalse()
        every { statusReader.get(proposalId, hostedKey) } returns
            McpProposalStatus(UUID.randomUUID(), "EXECUTED", OffsetDateTime.parse("2026-11-20T10:00:00Z"))
        val wrongId = statusTools.call(
            statusTool,
            statusArgs,
            hostedCaller,
            grants,
        ) as CustomerReadTools.Outcome.Refused
        assertThat(wrongId.unavailable).isTrue()
    }

    @Test
    fun `offered only to a grant that carries the propose capability`() {
        assertThat(tools.list(listOf(grant(CustomerCapabilities.READ_BALANCES))).map { it.name })
            .doesNotContain(CustomerReadTools.PROPOSE_PAYMENT)
        assertThat(tools.list(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT))).map { it.name })
            .containsExactly(CustomerReadTools.PROPOSE_PAYMENT)
    }

    @Test
    fun `connected proposals need the separate rollout flag and the exact verified connection`() {
        val grants = listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT))
        val bound = key.copy(connectionId = UUID.randomUUID())
        val who = caller.copy(grantKey = bound)
        val tool = CustomerReadTools.PROPOSE_PAYMENT
        assertThat(tools.list(grants, connectionBound = true)).isEmpty()
        assertThat(tools.call(tool, args(), who, grants)).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { store.create(any(), any()) }

        val enabled = CustomerReadTools(
            pdp,
            exchange,
            downstream,
            McpPiiMasker(mapper),
            mapper,
            CustomerPaymentProposer(store, mapper),
            boundBalance = null,
            boundProposalEnabled = true,
        )
        every { store.create(any(), match { it.connectionId == bound.connectionId }) } returns pending()
        assertThat(enabled.list(grants, connectionBound = true).map { it.name }).containsExactly(tool)
        assertThat(enabled.call(tool, args(), who, grants)).isInstanceOf(CustomerReadTools.Outcome.Allowed::class.java)
        verify(exactly = 1) { store.create(any(), match { it.connectionId == bound.connectionId }) }
    }

    @Test
    fun `hosted write needs its exact grant and uses only the hosted draft port`() {
        val hostedKey = GrantKey(key.partyId, "mcp-bank-hosted-chatgpt", null, UUID.randomUUID())
        val hostedCaller = caller.copy(clientId = hostedKey.clientId, grantKey = hostedKey, sessionId = null)
        val enabled = CustomerReadTools(
            pdp,
            exchange,
            downstream,
            McpPiiMasker(mapper),
            mapper,
            CustomerPaymentProposer(store, mapper),
            boundBalance = null,
            boundProposalEnabled = true,
        )
        val tool = CustomerReadTools.PROPOSE_PAYMENT
        val readOnly = listOf(grant(CustomerCapabilities.READ_BALANCES))
        val otherAccount = listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT, accountId = UUID.randomUUID()))
        val exact = listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT))
        assertThat(enabled.call(tool, args(), hostedCaller, readOnly))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        assertThat(enabled.call(tool, args(), hostedCaller, otherAccount))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { store.createHosted(any(), any()) }

        every { store.createHosted(any(), match { it.connectionId == hostedKey.connectionId }) } returns pending()
        assertThat(enabled.call(tool, args(), hostedCaller, exact))
            .isInstanceOf(CustomerReadTools.Outcome.Allowed::class.java)
        verify(exactly = 1) { store.createHosted(any(), match { it.connectionId == hostedKey.connectionId }) }
        verify(exactly = 0) { store.create(any(), any()) }
    }

    @Test
    fun `a read-only grant cannot propose and the store is never called`() {
        val out = call(listOf(grant(CustomerCapabilities.READ_BALANCES, CustomerCapabilities.READ_TRANSACTIONS)))
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        assertThat(queries).isEmpty()
        verify(exactly = 0) { store.create(any(), any()) }
    }

    @Test
    fun `a propose grant over ANOTHER account does not cover this debtor`() {
        val out = call(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT, accountId = UUID.randomUUID())))
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { store.create(any(), any()) }
    }

    @Test
    fun `invalid arguments are refused before the grant, the PDP and the store`() {
        val bad = (args() as com.fasterxml.jackson.databind.node.ObjectNode).put("amount", "1e3")
        val out = call(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)), bad) as CustomerReadTools.Outcome.Refused
        assertThat(out.message).startsWith("Invalid arguments:")
        assertThat(queries).isEmpty()
        verify(exactly = 0) { store.create(any(), any()) }
    }

    @Test
    fun `a token without a session cannot propose and the store is never called`() {
        val out = call(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)), who = caller.copy(sessionId = null))
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        assertThat((out as CustomerReadTools.Outcome.Refused).reason).contains("sid")
        assertThat(queries).isEmpty()
        verify(exactly = 0) { store.create(any(), any()) }
    }

    @Test
    fun `a PDP deny stops the call before the store`() {
        verdict = { AuthzDecision(allow = false, reason = "no") }
        val out = call(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)))
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { store.create(any(), any()) }
    }

    @Test
    fun `the PDP is asked for propose payment on the customer channel with the grant's capabilities`() {
        every { store.create(any(), any()) } returns pending()
        call(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)))
        val q = queries.single()
        assertThat(q.action).isEqualTo("propose.payment")
        assertThat(q.attributes["channel"]).isEqualTo("mcp-customer")
        assertThat(q.attributes["tool"]).isEqualTo(CustomerReadTools.PROPOSE_PAYMENT)
        assertThat(q.attributes["grantedCapabilities"]).isEqualTo(listOf(CustomerCapabilities.PROPOSE_PAYMENT))
        assertThat(q.principal.serviceAccount).isFalse()
    }

    @Test
    fun `an allowed proposal is masked, wrapped as untrusted data and names its grant - no token exchanged`() {
        every { store.create(any(), any()) } returns pending()
        val g = grant(CustomerCapabilities.PROPOSE_PAYMENT)
        val out = call(listOf(g)) as CustomerReadTools.Outcome.Allowed
        val text = out.result.content.single().text
        assertThat(out.grantId).isEqualTo(g.grantId)
        assertThat(out.capability).isEqualTo(CustomerCapabilities.PROPOSE_PAYMENT)
        assertThat(text).startsWith(McpUntrustedData.wrap("").substringBefore("\n"))
        // #17983 review: a creditor-qualified field is redacted whole (person words are checked first).
        assertThat(
            text,
        ).contains("PENDING").contains("\"creditorIban\":\"***\"").doesNotContain("CZ6508000000192000145399")
        // #17983 review: the bank-rendered summary is not on the masker's allow-list.
        assertThat(text).contains("\"summary\":\"***\"")
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
    }

    @Test
    fun `a store refusal for an expired grant asks the caller to drop the cached grant`() {
        every { store.create(any(), any()) } throws ProposalStoreRefusal(403, "PROPOSAL_NOT_PERMITTED")
        val out = call(listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT))) as CustomerReadTools.Outcome.Refused
        assertThat(out.invalidateGrant).isTrue()
        assertThat(out.unavailable).isFalse()
    }

    @Test
    fun `without a verified grant key nothing is proposed`() {
        val out = call(
            listOf(grant(CustomerCapabilities.PROPOSE_PAYMENT)),
            who = caller.copy(grantKey = null),
        ) as CustomerReadTools.Outcome.Refused
        assertThat(out.unavailable).isTrue()
        verify(exactly = 0) { store.create(any(), any()) }
    }
}
