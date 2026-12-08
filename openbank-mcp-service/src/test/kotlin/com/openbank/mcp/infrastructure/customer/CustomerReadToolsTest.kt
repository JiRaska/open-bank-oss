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
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.Base64
import java.util.Optional
import java.util.UUID

/** ADR-0383 D3/D4: a tool reaches data only for an account whose grant carries its capability. */
class CustomerReadToolsTest {
    private val mapper = ObjectMapper()
    private val exchange: CustomerTokenExchange = mockk()
    private val downstream: CustomerDownstream = mockk()
    private val queries = mutableListOf<AuthzQuery>()
    private var verdict: () -> AuthzDecision = { AuthzDecision(allow = true) }
    private val pdp = object : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery): AuthzDecision {
            queries += query
            return verdict()
        }
    }
    private val proposer: CustomerPaymentProposer = mockk()
    private val tools = CustomerReadTools(
        pdp,
        exchange,
        downstream,
        McpPiiMasker(mapper),
        mapper,
        proposer,
        null,
        boundProposalEnabled = false,
    )
    private val caller = CustomerReadTools.Caller(
        "c0ffee00-0000-0000-0000-000000000001",
        "customer-token",
        "mcp-local-test",
    )
    private val account = UUID.randomUUID()

    private fun grant(vararg caps: String, accountId: UUID = account) =
        CustomerGrant(UUID.randomUUID(), accountId, caps.toSet(), null)

    private fun args(vararg pairs: Pair<String, Any>): JsonNode = mapper.valueToTree(mapOf(*pairs))

    @Test
    fun `tools are offered only for the capabilities some grant carries`() {
        assertThat(tools.list(emptyList())).isEmpty()
        assertThat(tools.list(listOf(grant(CustomerCapabilities.READ_BALANCES))).map { it.name })
            .containsExactly(CustomerReadTools.GET_BALANCE)
        assertThat(
            tools.list(listOf(grant(CustomerCapabilities.VIEW_DETAILS, CustomerCapabilities.READ_TRANSACTIONS))).map {
                it.name
            },
        )
            .containsExactlyInAnyOrder(CustomerReadTools.LIST_ACCOUNTS, CustomerReadTools.LIST_TRANSACTIONS)
    }

    @Test
    fun `scoped tools use the grant projection and refuse legacy routes at the call boundary`() {
        val connection = GrantKey(UUID.randomUUID(), caller.clientId, "test-key", UUID.randomUUID())
        val scoped = caller.copy(grantKey = connection, sessionId = "test-session")
        val grants = listOf(
            grant(
                CustomerCapabilities.VIEW_DETAILS,
                CustomerCapabilities.READ_BALANCES,
                CustomerCapabilities.READ_TRANSACTIONS,
                CustomerCapabilities.PROPOSE_PAYMENT,
            ),
        )
        assertThat(tools.list(grants).map { it.name })
            .containsExactly("list_accounts", "get_balance", "list_transactions", "propose_payment")
        assertThat(tools.list(grants, connectionBound = true).map { it.name }).containsExactly("list_accounts")
        val accounts = tools.call("list_accounts", args(), scoped, grants) as CustomerReadTools.Outcome.Allowed
        assertThat(accounts.result.content.single().text)
            .contains(account.toString())
            .doesNotContain("get_balance", "list_transactions", "propose_payment")
        for (tool in listOf("get_balance", "list_transactions", "propose_payment")) {
            val result = tools.call(tool, args("accountId" to account.toString()), scoped, grants)
            assertThat((result as CustomerReadTools.Outcome.Refused).reason)
                .isEqualTo("tool not available for an MCP connection")
        }
        assertThat(queries.map { it.action }).containsExactly("query.account.readonly")
        verify(exactly = 0) { proposer.propose(any(), any(), any()) }
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
        verify(exactly = 0) { downstream.balances(any(), any()) }
        verify(exactly = 0) { downstream.transactions(any(), any(), any()) }
    }

    @Test
    fun `scope escalation - a balance grant cannot read transactions and nothing is exchanged`() {
        val out = tools.call(
            CustomerReadTools.LIST_TRANSACTIONS,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
    }

    @Test
    fun `an account outside every grant is refused before any exchange`() {
        val out = tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to UUID.randomUUID().toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
    }

    @Test
    fun `a failed exchange refuses and never reads`() {
        every { exchange.exchange(any(), any(), any()) } throws TokenExchangeRefused("nope")
        val out = tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        assertThat((out as CustomerReadTools.Outcome.Refused).unavailable).isTrue()
        verify(exactly = 0) { downstream.balances(any(), any()) }
    }

    @Test
    fun `an allowed read uses the exchanged balance token and is masked and wrapped`() {
        every { exchange.exchange("customer-token", caller.subject, DownstreamAudience.BALANCE) } returns "exchanged"
        every { downstream.balances("exchanged", account) } returns
            mapper.readTree("""{"accountId":"$account","available":"10.00","iban":"CZ6508000000192000145399"}""")
        val g = grant(CustomerCapabilities.READ_BALANCES)
        val out = tools.call(CustomerReadTools.GET_BALANCE, args("accountId" to account.toString()), caller, listOf(g))
        val allowed = out as CustomerReadTools.Outcome.Allowed
        assertThat(allowed.grantId).isEqualTo(g.grantId)
        val text = allowed.result.content.single().text
        assertThat(text).startsWith(McpUntrustedData.wrap("").substringBefore('\n'))
        assertThat(text).doesNotContain("CZ6508000000192000145399")
    }

    @Test
    fun `bound balance uses the original proof and refuses a mismatched permit without legacy fallback`() {
        val issuer = mockk<McpBoundBalanceIssuer>()
        val balance = mockk<McpBoundBalanceEndpoint>()
        val boundTools = boundBalanceTools(issuer, balance)
        val g = grant(CustomerCapabilities.READ_BALANCES)
        val claims = mapper.createObjectNode()
            .put("aud", DownstreamAudience.BALANCE.clientId)
            .put("scope", DownstreamAudience.BALANCE.scope)
            .put("sub", caller.subject)
            .put("azp", "openbank-mcp-read-delegation")
            .put("account_id", account.toString())
            .put("grant_id", g.grantId.toString())
        claims.putObject("cnf").put("x5t#S256", "A".repeat(43))
        every {
            issuer.issue(any(), any(), "customer-token", "original-proof", account, null, null)
        } answers { boundPermit(claims) }
        every { balance.read(account, match { it.startsWith("Bearer fixture.") }) } returns mapper.createObjectNode()
        val args = args("accountId" to account.toString())
        val boundCaller = caller.copy(resourceProof = "original-proof")
        assertThat(boundTools.call(CustomerReadTools.GET_BALANCE, args, boundCaller, listOf(g)))
            .isInstanceOf(CustomerReadTools.Outcome.Allowed::class.java)

        val connectionId = UUID.randomUUID()
        val connectionClaim = CustomerChannelAdmission.CLAIM_CONNECTION_ID
        val scopedKey = GrantKey(UUID.randomUUID(), caller.clientId, "test-key", connectionId)
        val scopedCaller = boundCaller.copy(grantKey = scopedKey)
        every {
            issuer.issue(any(), any(), "customer-token", "original-proof", account, connectionId, null)
        } answers { boundPermit(claims) }
        assertThat(boundTools.list(listOf(g), connectionBound = true).map { it.name })
            .containsExactly("list_accounts", "get_balance")
        claims.put(connectionClaim, connectionId.toString())
        assertThat(boundTools.call(CustomerReadTools.GET_BALANCE, args, scopedCaller, listOf(g)))
            .isInstanceOf(CustomerReadTools.Outcome.Allowed::class.java)
        val hostedCaller = scopedCaller.copy(grantKey = scopedKey.copy(keyThumbprint = null), resourceProof = null)
        every {
            issuer.issue(any(), any(), "customer-token", null, account, connectionId, any())
        } answers { boundPermit(claims) }
        assertThat(boundTools.call(CustomerReadTools.GET_BALANCE, args, hostedCaller, listOf(g)))
            .isInstanceOf(CustomerReadTools.Outcome.Allowed::class.java)
        verify(exactly = 1) { issuer.issue(any(), any(), "customer-token", null, account, connectionId, any()) }

        claims.put(connectionClaim, UUID.randomUUID().toString())
        assertThat(boundTools.call(CustomerReadTools.GET_BALANCE, args, scopedCaller, listOf(g)))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        claims.remove(connectionClaim)
        assertThat(boundTools.call(CustomerReadTools.GET_BALANCE, args, scopedCaller, listOf(g)))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)

        claims.put("account_id", UUID.randomUUID().toString())
        assertThat(boundTools.call(CustomerReadTools.GET_BALANCE, args, boundCaller, listOf(g)))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 3) { balance.read(any(), any()) }
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
        verify(exactly = 0) { downstream.balances(any(), any()) }
    }

    private fun boundBalanceTools(issuer: McpBoundBalanceIssuer, balance: McpBoundBalanceEndpoint): CustomerReadTools {
        val tls = Optional.of("sandbox-workload")
        val bound = McpBoundBalanceReader(
            issuer,
            balance,
            mapper,
            true,
            URI.create("https://issuer.test"),
            URI.create("https://balance.test"),
            tls,
            tls,
        )
        return CustomerReadTools(
            pdp,
            exchange,
            downstream,
            McpPiiMasker(mapper),
            mapper,
            proposer,
            bound,
            boundProposalEnabled = false,
        )
    }

    private fun boundPermit(claims: JsonNode): JsonNode {
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(claims))
        return mapper.createObjectNode()
            .put("access_token", "fixture.$payload.signature")
            .put("token_type", "Bearer")
            .put("expires_in", 30)
    }

    @Test
    fun `a downstream refusal is reported so the caller can drop the cached grant`() {
        every { exchange.exchange(any(), any(), any()) } returns "exchanged"
        every { downstream.transactions(any(), any(), any()) } throws DownstreamRefused(403)
        val out = tools.call(
            CustomerReadTools.LIST_TRANSACTIONS,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_TRANSACTIONS)),
        )
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.DownstreamRejected::class.java)
    }

    @Test
    fun `customer transactions retain their fields and use the shared free text formatting`() {
        val transaction = mapper.createObjectNode()
            .put("id", UUID.randomUUID().toString())
            .put("amount", 42.50)
            .put("currencyCode", "CZK")
            .putNull("completedAt")
            .put("category", "  Office   supplies  ")
            .put("description", "Monthly purchase")
        every {
            exchange.exchange("customer-token", caller.subject, DownstreamAudience.TRANSACTION)
        } returns "exchanged"
        every { downstream.transactions("exchanged", account, any()) } returns
            mapper.createArrayNode().add(transaction)

        val out = tools.call(
            CustomerReadTools.LIST_TRANSACTIONS,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_TRANSACTIONS)),
        ) as CustomerReadTools.Outcome.Allowed

        // #17983 review: a category that is not a single code token is redacted, like any free text.
        val expected = transaction.deepCopy().put("category", "***").put("description", "***")
        val rendered = mapper.writeValueAsString(mapper.createArrayNode().add(expected))
        assertThat(out.result.content.single().text).isEqualTo(McpUntrustedData.wrap(rendered))
    }

    @Test
    fun `list_accounts returns only the granted accounts and reads nothing downstream`() {
        val other = UUID.randomUUID()
        val out = tools.call(
            CustomerReadTools.LIST_ACCOUNTS,
            args(),
            caller,
            listOf(
                grant(CustomerCapabilities.VIEW_DETAILS, CustomerCapabilities.READ_BALANCES),
                grant(CustomerCapabilities.READ_BALANCES, accountId = other),
            ),
        ) as CustomerReadTools.Outcome.Allowed
        val text = out.result.content.single().text
        assertThat(text).contains(account.toString()).doesNotContain(other.toString())
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
    }

    @Test
    fun `bound balance only grant discovers its own selector via the narrow PDP action`() {
        val issuer = mockk<McpBoundBalanceIssuer>()
        val balance = mockk<McpBoundBalanceEndpoint>()
        val boundTools = boundBalanceTools(issuer, balance)
        val connection = GrantKey(UUID.randomUUID(), caller.clientId, "test-key", UUID.randomUUID())
        val scoped = caller.copy(grantKey = connection)
        val secondBalance = UUID.randomUUID()
        val unrelated = UUID.randomUUID()
        val grants = listOf(
            grant(CustomerCapabilities.READ_BALANCES, CustomerCapabilities.READ_TRANSACTIONS),
            grant(CustomerCapabilities.READ_BALANCES, accountId = secondBalance),
            grant(CustomerCapabilities.READ_TRANSACTIONS, accountId = unrelated),
        )
        assertThat(boundTools.list(grants, connectionBound = true).map { it.name })
            .containsExactly("list_accounts", "get_balance")
        assertThat(tools.list(grants, connectionBound = true)).isEmpty()
        val result = boundTools.call("list_accounts", args(), scoped, grants) as CustomerReadTools.Outcome.Allowed
        assertThat(result.capability).isEqualTo(CustomerCapabilities.READ_BALANCES)
        assertThat(result.result.content.single().text)
            .contains(account.toString(), secondBalance.toString(), "get_balance")
            .doesNotContain(unrelated.toString(), "list_transactions")
        assertThat(queries.single().action).isEqualTo("query.balance.readonly")
        assertThat(queries.single().attributes).containsEntry("tool", "list_balance_accounts")
            .containsEntry("grantedCapabilities", listOf(CustomerCapabilities.READ_BALANCES))
        verify(exactly = 0) { balance.read(any(), any()) }
        verify(exactly = 0) { issuer.issue(any(), any(), any(), any(), any(), any(), any()) }
        verdict = { AuthzDecision(allow = false) }
        assertThat(boundTools.call("list_accounts", args(), scoped, grants))
            .isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
    }

    @Test
    fun `mixed grants keep detail selection separate from balance only selectors`() {
        val boundTools = boundBalanceTools(mockk(), mockk())
        val connection = GrantKey(UUID.randomUUID(), caller.clientId, "test-key", UUID.randomUUID())
        val scoped = caller.copy(grantKey = connection)
        val balanceAccount = UUID.randomUUID()
        val grants = listOf(
            grant(CustomerCapabilities.VIEW_DETAILS).copy(
                accountType = "CURRENT",
                iban = "CZ6508000000192000145399",
                bban = "08000000192000145399",
            ),
            grant(CustomerCapabilities.READ_BALANCES, accountId = balanceAccount).copy(
                accountType = "SAVINGS",
                iban = "CZ6508000000192000145399",
                bban = "08000000192000145399",
            ),
        )
        val result = boundTools.call("list_accounts", args(), scoped, grants) as CustomerReadTools.Outcome.Allowed
        val text = result.result.content.single().text
            .removePrefix("${McpUntrustedData.OPEN}\n").removeSuffix("\n${McpUntrustedData.CLOSE}")
        val accounts = mapper.readTree(text).path("accounts")
        val detailed = accounts.first { it.path("accountId").asText() == account.toString() }
        assertThat(detailed.path("accountType").asText()).isEqualTo("CURRENT")
        // #17983 review: discovery passes the masker — the own IBAN as a tail, the BBAN not at all.
        assertThat(text).doesNotContain("CZ6508000000192000145399").doesNotContain("08000000192000145399")
        assertThat(detailed.path("iban").asText()).isEqualTo("****5399")
        assertThat(detailed.path("bban").asText()).isEqualTo("***")
        assertThat(detailed.path("tools").isArray).isTrue()
        val balanceOnly = accounts.first { it.path("accountId").asText() == balanceAccount.toString() }
        assertThat(balanceOnly.has("accountType")).isFalse()
        assertThat(balanceOnly.has("iban")).isFalse()
        assertThat(balanceOnly.has("bban")).isFalse()
        assertThat(queries.map { it.attributes["tool"] }).containsExactly("list_accounts", "list_balance_accounts")
    }

    @Test
    fun `a tool that is not on this channel is refused`() {
        val out = tools.call("execute_payment", args(), caller, listOf(grant(CustomerCapabilities.READ_BALANCES)))
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
    }

    @Test
    fun `the PDP sees the customer on the customer channel with the grant's capabilities`() {
        every { exchange.exchange(any(), any(), any()) } returns "exchanged"
        every { downstream.balances(any(), any()) } returns mapper.readTree("{}")
        tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        val q = queries.single()
        assertThat(q.action).isEqualTo("query.balance.readonly")
        assertThat(q.principal.type).isEqualTo("HUMAN")
        assertThat(q.principal.serviceAccount).isFalse()
        assertThat(q.principal.roles).isEmpty()
        assertThat(q.attributes["channel"]).isEqualTo("mcp-customer")
        assertThat(q.attributes["client"]).isEqualTo("mcp-local-test")
        assertThat(q.attributes["grantedCapabilities"]).isEqualTo(listOf(CustomerCapabilities.READ_BALANCES))
    }

    @Test
    fun `a policy deny refuses before any exchange`() {
        verdict = { AuthzDecision(allow = false, reason = "no") }
        val out = tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        assertThat(out).isInstanceOf(CustomerReadTools.Outcome.Refused::class.java)
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
    }

    @Test
    fun `a PDP error refuses as unavailable before any exchange`() {
        verdict = { throw IllegalStateException("opa down") }
        val out = tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        assertThat((out as CustomerReadTools.Outcome.Refused).unavailable).isTrue()
        verify(exactly = 0) { exchange.exchange(any(), any(), any()) }
    }

    @Test
    fun `a downstream 5xx or timeout is an audited unavailable refusal that drops the cached grant`() {
        every { exchange.exchange(any(), any(), any()) } returns "exchanged"
        every { downstream.balances(any(), any()) } throws jakarta.ws.rs.WebApplicationException(503)
        val out = tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        val refused = out as CustomerReadTools.Outcome.Refused
        assertThat(refused.unavailable).isTrue()
        assertThat(refused.invalidateGrant).isTrue()
    }

    @Test
    fun `an unexpected exchange failure is an unavailable refusal, never an escape`() {
        every { exchange.exchange(any(), any(), any()) } throws IllegalStateException("boom")
        val out = tools.call(
            CustomerReadTools.GET_BALANCE,
            args("accountId" to account.toString()),
            caller,
            listOf(grant(CustomerCapabilities.READ_BALANCES)),
        )
        assertThat((out as CustomerReadTools.Outcome.Refused).unavailable).isTrue()
        verify(exactly = 0) { downstream.balances(any(), any()) }
    }

    @Test
    fun `a cancellation propagates instead of becoming a refusal`() {
        every { exchange.exchange(any(), any(), any()) } returns "exchanged"
        every { downstream.balances(any(), any()) } throws
            kotlin.coroutines.cancellation.CancellationException("cancelled")
        org.assertj.core.api.Assertions.assertThatThrownBy {
            tools.call(
                CustomerReadTools.GET_BALANCE,
                args("accountId" to account.toString()),
                caller,
                listOf(grant(CustomerCapabilities.READ_BALANCES)),
            )
        }.isInstanceOf(kotlin.coroutines.cancellation.CancellationException::class.java)
    }

    @Test
    fun `a cancellation during the token exchange propagates instead of becoming a refusal`() {
        every { exchange.exchange(any(), any(), any()) } throws
            kotlin.coroutines.cancellation.CancellationException("cancelled")
        org.assertj.core.api.Assertions.assertThatThrownBy {
            tools.call(
                CustomerReadTools.GET_BALANCE,
                args("accountId" to account.toString()),
                caller,
                listOf(grant(CustomerCapabilities.READ_BALANCES)),
            )
        }.isInstanceOf(kotlin.coroutines.cancellation.CancellationException::class.java)
        verify(exactly = 0) { downstream.balances(any(), any()) }
    }
}
