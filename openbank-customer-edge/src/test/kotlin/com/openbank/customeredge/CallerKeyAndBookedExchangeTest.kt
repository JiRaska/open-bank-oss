// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CallerIdempotencyKey
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

class CallerKeyAndBookedExchangeTest {
    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val mapper = ObjectMapper()
    private val cutover = LocalDate.parse(CallerIdempotencyKey.DEFAULT_AUTOPILOT_SCOPE_FROM)

    private val forwarded = mutableListOf<String>()
    private var booked = reply(sell = "100.00", buy = "2500.00")

    private val upstream = mockk<UpstreamClient> {
        every { get(any(), any()) } answers {
            val url = firstArg<String>()
            val body = when {
                url.endsWith("/pockets") ->
                    """{"pockets":[{"currencyCode":"CZK","isPrimary":true,"status":"ACTIVE"},""" +
                        """{"currencyCode":"EUR","status":"ACTIVE"}]}"""
                url.contains("/balances/") -> """{"balances":[{"currency":"EUR","bookedAmount":"100.00"}]}"""
                url.contains("/fx/rates/") -> """{"bidRate":"24.00"}"""
                else -> """{"id":"$account","partyId":"$party"}"""
            }
            Response.ok(body).build()
        }
        every { post(match { it.endsWith("/api/v1/transactions") }, any(), any()) } answers {
            forwarded += mapper.readTree(thirdArg<String>()).path("idempotencyKey").asText()
            Response.status(201).entity(booked).build()
        }
    }

    private val edge = CustomerEdgeResource(
        upstream,
        mockk(relaxed = true),
        inMemoryPaymentSessionStore(),
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ).apply {
        partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
        jwt = mockk {
            every { getClaim<String>("party_id") } returns party.toString()
            every { subject } returns party.toString()
        }
        objectMapper = mapper
        accountServiceUrl = "http://account"
        balanceServiceUrl = "http://balance"
        fxServiceUrl = "http://fx"
        productCatalogUrl = "http://catalog"
        transactionServiceUrl = "http://tx"
    }

    private fun reply(sell: String, buy: String) =
        """{"id":"11111111-1111-1111-1111-111111111111","amount":$buy,"currencyCode":"CZK","exchangeLegs":[""" +
            """{"currencyCode":"EUR","amount":${sell}0000,"direction":"DBIT"},""" +
            """{"currencyCode":"CZK","amount":${buy}0000,"direction":"CRDT"}]}"""

    private fun body(response: Response) = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(response.entity)

    private val routes = mapOf<String, (String?) -> Response>(
        "convert" to { key -> edge.convertPocket(account, "EUR", key) },
        "exchange" to { key -> edge.exchangePocket(account, "EUR", """{"toCurrency":"CZK","amount":"100"}""", key) },
    )

    @Test
    fun `a fresh booking is reported with the quoted rate`() {
        booked = reply(sell = "100.00", buy = "2400.00")
        routes.forEach { (name, call) ->
            val out = body(call(null))
            assertThat(out.path("sellAmount").asText()).`as`(name).isEqualTo("100.00")
            assertThat(out.path("buyAmount").asText()).`as`(name).isEqualTo("2400.00")
            assertThat(out.path("rate").asText()).`as`(name).isEqualTo("24")
        }
    }

    @Test
    fun `a replay reports what was booked and not the repriced plan`() {
        routes.forEach { (name, call) ->
            val out = body(call("retry-1"))
            assertThat(out.path("sellCurrency").asText()).`as`(name).isEqualTo("EUR")
            assertThat(out.path("buyCurrency").asText()).`as`(name).isEqualTo("CZK")
            assertThat(out.path("buyAmount").asText()).`as`(name).isEqualTo("2500.00")
            assertThat(out.path("rate").asText()).`as`(name).isEqualTo("25")
        }
    }

    @Test
    fun `a success without the booked legs reports no figures`() {
        booked = """{"id":"11111111-1111-1111-1111-111111111111","status":"COMPLETED"}"""
        routes.forEach { (name, call) ->
            val response = call("retry-1")
            assertThat(response.status).`as`(name).isEqualTo(502)
            assertThat(body(response).path("error").asText()).`as`(name).isEqualTo("booked_amounts_unavailable")
        }
    }

    @Test
    fun `a caller key is forwarded scoped to the party and stably`() {
        routes.values.forEach { call ->
            call("interest-withholding-1")
            call("interest-withholding-1")
        }
        assertThat(forwarded).containsOnly(CallerIdempotencyKey.scoped(party, "interest-withholding-1", cutover))
        assertThat(forwarded.first()).startsWith(CallerIdempotencyKey.PREFIX)
    }

    @Test
    fun `no key in a back-office form is forwarded as sent`() {
        val id = UUID.randomUUID()
        listOf(
            "domestic-settlement-$id",
            "sepa-settlement-$id",
            "sct-inst-settlement-$id",
            "swift-settlement-$id",
            "sepa-reversal-$id",
            "interest-withholding-$id",
            "welcome-bonus-$id",
            "card-clearing:$id:h:abc",
            "loan:$id:inst:1:repayment-debit",
            "so-sdd-$id-UMR-2027-01-01",
            "fee-$id-$id-$id-CZK",
            "fee-reversal-$id-$id-$id-CZK",
            "record-only:billing:$id",
            "mcp-proposal-$id",
            "${CallerIdempotencyKey.PREFIX}anything",
            "x".repeat(300),
        ).forEach { key ->
            val scoped = CallerIdempotencyKey.scoped(party, key, cutover)!!
            assertThat(scoped).`as`(key).startsWith(CallerIdempotencyKey.PREFIX).isNotEqualTo(key)
            assertThat(scoped.length).isLessThanOrEqualTo(100)
            assertThat(CallerIdempotencyKey.scoped(UUID.randomUUID(), key, cutover)).`as`(key).isNotEqualTo(scoped)
        }
    }

    @Test
    fun `keys clients already hold across a rollout are unchanged`() {
        listOf(
            UUID.randomUUID().toString(),
            UUID.randomUUID().toString().uppercase(),
            "autopilot-stash_live-3100-${cutover.minusDays(1)}",
        ).forEach { assertThat(CallerIdempotencyKey.scoped(party, it, cutover)).isEqualTo(it) }
        assertThat(CallerIdempotencyKey.scoped(party, " ", cutover)).isNull()
        assertThat(CallerIdempotencyKey.scoped(party, null, cutover)).isNull()
    }

    @Test
    fun `an autopilot key dated from the cutover is bound to the party`() {
        listOf(cutover, cutover.plusDays(1), cutover.plusYears(1)).forEach { day ->
            val key = "autopilot-stash_live-3100-$day"
            val mine = CallerIdempotencyKey.scoped(party, key, cutover)
            assertThat(mine).`as`(key).startsWith(CallerIdempotencyKey.PREFIX)
            assertThat(CallerIdempotencyKey.scoped(party, key, cutover)).isEqualTo(mine)
            assertThat(CallerIdempotencyKey.scoped(UUID.randomUUID(), key, cutover)).isNotEqualTo(mine)
        }
        assertThat(CallerIdempotencyKey.scoped(party, "autopilot-stash_live-3100-2027-99-99", cutover))
            .startsWith(CallerIdempotencyKey.PREFIX)
    }

    @Test
    fun `the routes apply the configured autopilot cutover`() {
        val key = "autopilot-stash_live-3100-2027-03-10"
        edge.autopilotKeyScopeFrom = LocalDate.parse("2027-03-11")
        routes.values.forEach { it(key) }
        assertThat(forwarded).containsOnly(key)

        forwarded.clear()
        edge.autopilotKeyScopeFrom = LocalDate.parse("2027-03-10")
        routes.values.forEach { it(key) }
        assertThat(forwarded).containsOnly(CallerIdempotencyKey.scoped(party, key, edge.autopilotKeyScopeFrom))
        assertThat(forwarded.first()).startsWith(CallerIdempotencyKey.PREFIX)
    }
}
