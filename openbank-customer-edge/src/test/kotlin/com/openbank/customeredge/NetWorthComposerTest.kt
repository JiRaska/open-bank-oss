// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.NetWorthComposer
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The composition has exactly one property worth defending, and every test here is about it:
 * **a branch whose owner did not answer must never contribute zero.**
 *
 * A fan-out that fails soft produces a smaller number that still renders, and the customer reads
 * it as fact. So each test that exercises a failure asserts BOTH that the branch says UNAVAILABLE
 * and that the totals refuse to call themselves complete — either alone would pass against a
 * composer that had quietly dropped the branch.
 */
class NetWorthComposerTest {

    private val party = UUID.randomUUID()
    private val accountId = UUID.randomUUID()
    private val entityId = UUID.randomUUID()
    private val accountBase = "http://account-service.core.svc:8100"
    private val balanceBase = "http://balance-service.balances.svc:8104"
    private val lendingBase = "http://lending-service.lending.svc:8126"
    private val wealthBase = "http://wealth-service.wealth.svc:8154"
    private val partyBase = "http://party-service.party.svc:8111"

    private val mapper = ObjectMapper()

    private fun composer(upstream: UpstreamClient) = NetWorthComposer().apply {
        this.upstream = upstream
        this.objectMapper = mapper
        this.clock = Clock.fixed(Instant.parse("2026-09-13T08:00:00Z"), ZoneOffset.UTC)
        this.accountServiceUrl = accountBase
        this.balanceServiceUrl = balanceBase
        this.lendingServiceUrl = lendingBase
        this.wealthServiceUrl = wealthBase
        this.partyServiceUrl = partyBase
    }

    private fun ok(json: String): Response = Response.ok(json).build()
    private fun down(): Response = Response.status(503).build()

    private val accountsUrl = "$accountBase/api/v1/accounts?partyId=$party&limit=50"

    /** One `AccountResponse` as account-service serialises it: the IBAN is `accountNumber`. */
    private fun accountRow(id: UUID) =
        """{"id":"$id","accountNumber":"CZ6508000000192000145399","accountType":"CURRENT",
            "partyId":"$party","productId":"$entityId","currencyCode":"CZK","status":"ACTIVE",
            "openedAt":"2026-01-01T00:00:00Z","standing":{"mayDebit":true,"mayCredit":true,"reason":null}}"""

    /** account-service answers a `CursorPage`, never a bare array. */
    private fun accountsPage(vararg rows: String, hasNextPage: Boolean = false) =
        """{"data":[${rows.joinToString(",")}],"pagination":{"limit":50,"hasNextPage":$hasNextPage}}"""

    /** One domain `Balance` as balance-service serialises it: the figure is `bookedAmount`. */
    private fun pocket(currency: String, booked: String) =
        """{"id":"$entityId","accountId":"$accountId","currency":"$currency","bookedAmount":$booked,
            "availableAmount":$booked,"reservedAmount":0,"pendingAmount":0,"updatedAt":"2026-09-13T08:00:00Z",
            "version":1,"arrangedOverdraftLimit":0,"notYetEffectiveCredit":0,"effectiveAvailableAmount":$booked}"""

    private fun balances(vararg pockets: String) = """{"balances":[${pockets.joinToString(",")}]}"""

    private fun money(amount: String, currency: String = "CZK") =
        """{"amount":$amount,"currency":{"code":"$currency","defaultFractionDigits":2},"isNonNegative":true,
            "isZero":false,"isNegative":false,"isPositive":true}"""

    /** One row of lending-service's loan list: `principal` is the amount lent, never what is owed. */
    private fun loanRow(outstanding: String, status: String = "ACTIVE") =
        """{"id":"$entityId","partyId":"$party","principal":${money("3000000.00")},"status":"$status",
            "contractNumber":"UV-2026-000042","outstandingPrincipal":$outstanding}"""

    private fun loansAnswer(vararg rows: String): com.fasterxml.jackson.databind.JsonNode {
        val upstream = healthyUpstream()
        every { upstream.get("$lendingBase/api/v1/lending/loans?partyId=$party", party.toString()) } returns
            ok("[${rows.joinToString(",")}]")
        return composer(upstream).compose(party)
    }

    /** Every upstream healthy, unless a test overrides one. */
    private fun healthyUpstream(): UpstreamClient = mockk<UpstreamClient>().also { u ->
        // account-service without `partyId` is a 400, so that is what an unscoped read gets here too.
        every { u.get("$accountBase/api/v1/accounts", party.toString()) } returns
            Response.status(400).entity("""{"error":"partyId is required"}""").build()
        every { u.get(accountsUrl, party.toString()) } returns ok(accountsPage(accountRow(accountId)))
        every { u.get("$balanceBase/api/v1/balances/$accountId", party.toString()) } returns
            ok(balances(pocket("CZK", "150000.00")))
        every { u.get("$lendingBase/api/v1/lending/loans?partyId=$party", party.toString()) } returns
            ok("[${loanRow(money("2000000.00"))}]")
        every { u.get("$wealthBase/api/v1/holdings", party.toString()) } returns
            ok(
                """[{"holdingType":"REAL_ESTATE","label":"Flat","attributableAmount":5000000.00,
                   "currency":"CZK","isLiability":false,"valuationSource":"CUSTOMER_DECLARED",
                   "valuationAgeDays":1200}]
                """.trimIndent().replace("\n", ""),
            )
        every { u.get("$partyBase/api/v1/parties/$party/acting-for", party.toString()) } returns
            ok("""[{"partyId":"$entityId","legalName":"Příklad s.r.o."}]""")
    }

    private fun branch(root: com.fasterxml.jackson.databind.JsonNode, name: String) =
        root.path("branches").first { it.path("branch").asText() == name }

    private fun czk(root: com.fasterxml.jackson.databind.JsonNode) =
        root.path("totals").path("byCurrency").first { it.path("currency").asText() == "CZK" }
            .path("amount").decimalValue()

    @Test
    fun `the happy path nets liabilities against assets, per currency`() {
        val root = composer(healthyUpstream()).compose(party)

        // 150 000 cash + 5 000 000 declared - 2 000 000 mortgage
        assertThat(czk(root)).isEqualByComparingTo("3150000.00")
        assertThat(root.path("totals").path("complete").asBoolean()).isTrue()
        assertThat(root.path("totals").path("converted").asBoolean()).isFalse()
    }

    @Test
    fun `a branch whose owner is down is UNAVAILABLE and the total refuses to call itself complete`() {
        val upstream = healthyUpstream()
        every { upstream.get("$lendingBase/api/v1/lending/loans?partyId=$party", party.toString()) } returns down()

        val root = composer(upstream).compose(party)
        val loans = branch(root, "LOANS")

        // Both halves matter. Without the first, a composer that dropped the branch silently would
        // pass; without the second, one that reported UNAVAILABLE and still summed zero would.
        assertThat(loans.path("status").asText()).isEqualTo("UNAVAILABLE")
        assertThat(loans.path("leaves")).isEmpty()
        assertThat(root.path("totals").path("complete").asBoolean()).isFalse()
        assertThat(root.path("totals").path("missingBranches").map { it.asText() }).contains("LOANS")

        // And the decisive one: the mortgage must NOT have been netted off as zero. Had the branch
        // contributed zero, this would read 5 150 000 and look like a perfectly good answer.
        assertThat(czk(root)).isEqualByComparingTo("5150000.00")
        assertThat(root.path("totals").path("contributingBranches").map { it.asText() })
            .doesNotContain("LOANS")
    }

    @Test
    fun `an upstream that throws is UNAVAILABLE, not a 500 for the whole composition`() {
        val upstream = healthyUpstream()
        every { upstream.get("$wealthBase/api/v1/holdings", party.toString()) } throws
            RuntimeException("connection reset")

        val root = composer(upstream).compose(party)

        assertThat(branch(root, "DECLARED_HOLDINGS").path("status").asText()).isEqualTo("UNAVAILABLE")
        // The customer can still see their cash while one upstream is down.
        assertThat(branch(root, "CASH").path("status").asText()).isEqualTo("AVAILABLE")
        assertThat(root.path("totals").path("complete").asBoolean()).isFalse()
    }

    @Test
    fun `unparseable JSON is UNAVAILABLE, not an empty AVAILABLE branch`() {
        val upstream = healthyUpstream()
        every { upstream.get("$lendingBase/api/v1/lending/loans?partyId=$party", party.toString()) } returns
            ok("not json at all")

        assertThat(branch(composer(upstream).compose(party), "LOANS").path("status").asText())
            .isEqualTo("UNAVAILABLE")
    }

    @Test
    fun `an owner that answers with nothing is AVAILABLE and empty, which is a different fact`() {
        val upstream = healthyUpstream()
        every { upstream.get("$lendingBase/api/v1/lending/loans?partyId=$party", party.toString()) } returns ok("[]")

        val root = composer(upstream).compose(party)
        val loans = branch(root, "LOANS")

        assertThat(loans.path("status").asText()).isEqualTo("AVAILABLE")
        assertThat(loans.path("leaves")).isEmpty()
        // "no loans" is a complete answer; "could not ask" is not.
        assertThat(root.path("totals").path("complete").asBoolean()).isTrue()
    }

    @Test
    fun `a declared holding keeps its source and its age on the wire`() {
        val root = composer(healthyUpstream()).compose(party)
        val leaf = branch(root, "DECLARED_HOLDINGS").path("leaves").first()

        // Without these two the app cannot tell a bank figure from something the customer typed
        // years ago, and ADR-0301 D2 exists to prevent exactly that.
        assertThat(leaf.path("valuationSource").asText()).isEqualTo("CUSTOMER_DECLARED")
        assertThat(leaf.path("valuationAgeDays").asLong()).isEqualTo(1200L)
        assertThat(leaf.path("owningService").asText()).isEqualTo("wealth-service")
    }

    @Test
    fun `entity stakes carry no amount and move no total`() {
        val root = composer(healthyUpstream()).compose(party)
        val stakes = branch(root, "ENTITY_STAKES")
        val leaf = stakes.path("leaves").first()

        assertThat(stakes.path("status").asText()).isEqualTo("AVAILABLE")
        assertThat(leaf.path("valued").asBoolean()).isFalse()
        assertThat(leaf.has("amount")).isFalse()
        // The total is unchanged by their presence — a zero here would be the same lie as a
        // missing branch contributing zero.
        assertThat(czk(root)).isEqualByComparingTo("3150000.00")
    }

    @Test
    fun `currencies are never mixed`() {
        val upstream = healthyUpstream()
        every { upstream.get("$balanceBase/api/v1/balances/$accountId", party.toString()) } returns
            ok(balances(pocket("CZK", "100.00"), pocket("EUR", "50.00")))

        val totals = composer(upstream).compose(party).path("totals").path("byCurrency")
        val eur = totals.first { it.path("currency").asText() == "EUR" }.path("amount").decimalValue()

        assertThat(eur).isEqualByComparingTo("50.00")
        assertThat(totals).hasSize(2)
    }

    @Test
    fun `a balance read that fails does not silently zero that account`() {
        val upstream = healthyUpstream()
        every { upstream.get("$balanceBase/api/v1/balances/$accountId", party.toString()) } returns down()

        val root = composer(upstream).compose(party)

        assertThat(branch(root, "CASH").path("status").asText()).isEqualTo("UNAVAILABLE")
        assertThat(root.path("totals").path("complete").asBoolean()).isFalse()
    }

    @Test
    fun `every leaf names the service that answered for it`() {
        val root = composer(healthyUpstream()).compose(party)
        val sources = root.path("branches").flatMap { b -> b.path("leaves").map { it.path("owningService").asText() } }

        assertThat(sources).isNotEmpty
        assertThat(sources).allSatisfy { assertThat(it).isNotBlank() }
    }

    @Test
    fun `cash reads the account page and balance fields as the owners serialise them`() {
        val cash = branch(composer(healthyUpstream()).compose(party), "CASH")

        assertThat(cash.path("status").asText()).isEqualTo("AVAILABLE")
        val leaf = cash.path("leaves").single()
        assertThat(leaf.path("amount").decimalValue()).isEqualByComparingTo("150000.00")
        assertThat(leaf.path("currency").asText()).isEqualTo("CZK")
        assertThat(leaf.path("label").asText()).isEqualTo("CZ6508000000192000145399")
    }

    @Test
    fun `an account answer that is not a page is UNAVAILABLE, not a customer without accounts`() {
        val upstream = healthyUpstream()
        every { upstream.get(accountsUrl, party.toString()) } returns ok("""{"error":"unexpected"}""")

        assertThat(branch(composer(upstream).compose(party), "CASH").path("status").asText())
            .isEqualTo("UNAVAILABLE")
    }

    @Test
    fun `a balance answer without a readable booked amount is UNAVAILABLE, never zero`() {
        val unreadable = listOf(
            """{"balances":[{"currency":"CZK","bookedBalance":150000.00}]}""",
            """{"balances":[{"currency":"CZK","bookedAmount":null}]}""",
            """{"balances":[{"bookedAmount":150000.00}]}""",
            """[{"currency":"CZK","bookedAmount":150000.00}]""",
        )
        unreadable.forEach { body ->
            val upstream = healthyUpstream()
            every { upstream.get("$balanceBase/api/v1/balances/$accountId", party.toString()) } returns ok(body)

            val root = composer(upstream).compose(party)

            assertThat(branch(root, "CASH").path("status").asText()).describedAs(body).isEqualTo("UNAVAILABLE")
            assertThat(root.path("totals").path("complete").asBoolean()).describedAs(body).isFalse()
        }
    }

    @Test
    fun `accounts beyond the first page make the cash branch truncated and the total incomplete`() {
        val upstream = healthyUpstream()
        every { upstream.get(accountsUrl, party.toString()) } returns
            ok(accountsPage(accountRow(accountId), hasNextPage = true))

        val root = composer(upstream).compose(party)

        assertThat(branch(root, "CASH").path("truncated").asBoolean()).isTrue()
        assertThat(root.path("totals").path("complete").asBoolean()).isFalse()
    }

    @Test
    fun `a loan counts with what is still owed, in its own currency`() {
        val root = loansAnswer(loanRow(money("1800.00", "EUR")))
        val leaf = branch(root, "LOANS").path("leaves").single()

        assertThat(leaf.path("amount").decimalValue()).isEqualByComparingTo("1800.00")
        assertThat(leaf.path("currency").asText()).isEqualTo("EUR")
        assertThat(leaf.path("liability").asBoolean()).isTrue()
        assertThat(leaf.path("label").asText()).isEqualTo("UV-2026-000042")
        val eur = root.path("totals").path("byCurrency").first { it.path("currency").asText() == "EUR" }
        assertThat(eur.path("amount").decimalValue()).isEqualByComparingTo("-1800.00")
        assertThat(root.path("totals").path("complete").asBoolean()).isTrue()
    }

    @Test
    fun `a loan that owes nothing is no liability and leaves the total complete`() {
        val root = loansAnswer(loanRow(money("0.00"), status = "CLOSED"))

        assertThat(branch(root, "LOANS").path("status").asText()).isEqualTo("AVAILABLE")
        assertThat(branch(root, "LOANS").path("leaves")).isEmpty()
        assertThat(root.path("totals").path("complete").asBoolean()).isTrue()
    }

    /** One unreadable loan hides the readable one too: a partial debt would look like the whole. */
    @Test
    fun `a loan without a readable outstanding amount is UNAVAILABLE, never a zero debt`() {
        val unreadable = mapOf(
            "null, as for a written-off loan" to loanRow("null", status = "WRITTEN_OFF"),
            "missing, as before lending published it" to
                """{"id":"$entityId","status":"ACTIVE","principal":${money("2000000.00")}}""",
            "without a currency" to loanRow("""{"amount":100.00}"""),
            "a bare number, whose currency would be a guess" to loanRow("100.00"),
        )

        unreadable.forEach { (case, row) ->
            val root = loansAnswer(loanRow(money("500.00")), row)

            assertThat(branch(root, "LOANS").path("status").asText()).describedAs(case).isEqualTo("UNAVAILABLE")
            assertThat(branch(root, "LOANS").path("leaves")).describedAs(case).isEmpty()
            assertThat(root.path("totals").path("complete").asBoolean()).describedAs(case).isFalse()
            assertThat(root.path("totals").path("missingBranches").map { it.asText() }).contains("LOANS")
        }
    }
}
