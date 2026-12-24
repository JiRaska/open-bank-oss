// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.application.port.out.BusinessSigningPort
import com.openbank.customeredge.application.port.out.SigningReply
import com.openbank.customeredge.infrastructure.rest.BusinessSigningHandlers
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.DecimalBounds
import com.openbank.customeredge.infrastructure.rest.EdgeJson
import com.openbank.customeredge.infrastructure.rest.EdgeJson.decimalString
import com.openbank.customeredge.infrastructure.rest.SigningPolicySummary
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.util.UUID

/** A route that takes an amount refuses one outside the bounds, before it writes anything upstream. */
class MoneyRouteAmountBoundsTest {
    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val mapper = ObjectMapper()

    /** Strict: it answers reads only, so a write or a challenge spent for a refused amount fails the test. */
    private val upstream = mockk<UpstreamClient> {
        every { get(match { it.contains("/api/v1/accounts/") }, any()) } answers {
            val id = firstArg<String>().substringAfterLast('/')
            Response.ok("""{"id":"$id","partyId":"$party","accountNumber":"CZ6508000000192000145399"}""").build()
        }
        every { get(match { it.contains("/parties/") }, any()) } returns
            Response.ok("""{"legalName":"Jana Testovací"}""").build()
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
        partyServiceUrl = "http://party"
        lendingServiceUrl = "http://lending"
    }

    @Test
    fun `a route that takes an amount refuses one outside the bounds`() {
        val payment = """"debtorAccountId":"$account","currency":"EUR","creditorName":"Jan","bic":"DEUTDEFF",""" +
            """"creditorIban":"DE89370400440532013000""""
        val routes = mapOf<String, (String) -> Response>(
            "domestic" to { amount ->
                edge.createDomesticPayment(
                    """{"debtorAccountId":"$account","currency":"CZK","creditorName":"Jan",""" +
                        """"creditorAccountNumber":"19-2000145399/0800","amount":$amount}""",
                    null,
                    null,
                )
            },
            "sepa" to { edge.createSepaPayment("""{$payment,"amount":$it}""", null, null) },
            "sepaInstant" to { edge.createSepaInstant("""{$payment,"amount":$it}""", null, null) },
            "swift" to { edge.createSwift("""{$payment,"amount":$it}""", null, null) },
            "transfer" to {
                edge.createTransfer("""{"sourceAccountId":"$account","targetAccountId":"$other","amount":$it}""", null)
            },
            "exchange" to {
                edge.exchangePocket(account, "CZK", """{"toCurrency":"EUR","amount":$it}""", null)
            },
            "paymentSession" to {
                edge.createPaymentSession("""{"creditorAccountId":"$account","requestedAmount":$it}""")
            },
            "loanApplication" to { edge.applyForLoan(request(it)) },
            "creditQuote" to { edge.quoteCredit(request(it)) },
        )
        routes.forEach { (name, call) ->
            OUTSIDE.forEach { amount ->
                val answer = call(""""$amount"""")
                assertThat(answer.status).`as`("$name $amount").isEqualTo(BAD_REQUEST)
                assertThat(answer.entity.toString()).`as`("$name $amount").containsIgnoringCase("amount")
            }
        }
        // As a JSON number, on the route that reads numbers without rounding them to a double.
        listOf("1E400", "1E-400", "1E15").forEach { amount ->
            assertThat(routes.getValue("domestic")(amount).status).`as`(amount).isEqualTo(BAD_REQUEST)
        }
    }

    @Test
    fun `a signing policy with an amount outside the bounds is not forwarded`() {
        val company = UUID.randomUUID()
        val signing = mockk<BusinessSigningPort> {
            every { changePolicy(company, any()) } returns SigningReply(ACCEPTED, """{"id":"a"}""")
        }
        val handlers = BusinessSigningHandlers(
            signing,
            mockk(),
            mockk { every { resolve(any()) } answers { firstArg() } },
            mockk { every { resolve(any(), any()) } returns company },
            upstream,
            mockk(relaxed = true),
        ).apply {
            jwt = edge.jwt
            objectMapper = mapper
        }
        val policies = listOf<(String) -> String>(
            { """{"rules":[{"minAmount":$it,"requiredSignatures":2}]}""" },
            { """{"rules":[{"requiredSignatures":1},{"maxAmount":$it,"requiredSignatures":2}]}""" },
            { """{"rules":[{"requiredSignatures":1}],"trustedPayeeCap":$it}""" },
        )
        val outside = (OUTSIDE.map { "\"$it\"" } + "1E400").map { """{"amount":$it,"currency":"CZK"}""" }
        policies.forEach { policy ->
            outside.forEach {
                assertThat(handlers.changeSigningPolicy("$company", policy(it)).status).`as`(it).isEqualTo(BAD_REQUEST)
            }
        }
        verify(exactly = 0) { signing.changePolicy(any(), any()) }
        policies.forEach { policy ->
            listOf("""{"amount":"50000","currency":"CZK"}""", "null").forEach {
                assertThat(handlers.changeSigningPolicy("$company", policy(it)).status).`as`(it).isEqualTo(ACCEPTED)
            }
        }
    }

    @Test
    fun `the parser takes ordinary amounts as they were written`() {
        listOf("0.01", "250.00", "1E+3", "999999999999999.99", "-5").forEach { amount ->
            assertThat(DecimalBounds.MONEY.parse(amount)).`as`(amount).isEqualByComparingTo(amount)
            assertThat(DecimalBounds.MONEY.text(mapper.valueToTree(amount))).isEqualTo(amount)
        }
        assertThat(DecimalBounds.MONEY.text(EdgeJson.mapper.readTree("250.5"))).isEqualTo("250.5")
        assertThat(DecimalBounds.MONEY.text(EdgeJson.mapper.readTree("1E+3"))).isEqualTo("1000")
        (OUTSIDE + listOf("", " ", "1,5")).forEach { assertThat(DecimalBounds.MONEY.parse(it)).`as`(it).isNull() }
        listOf("null", "true", "{}", "[1]").forEach {
            assertThat(DecimalBounds.MONEY.parse(mapper.readTree(it))).`as`(it).isNull()
        }
    }

    @Test
    fun `a projected decimal is bounded too, but wide enough for rates and units`() {
        fun projected(value: String) = EdgeJson.mapper.readTree("""{"v":$value}""").decimalString("v")
        assertThat(projected("\"0.123456789012345678901234\"")).isEqualTo("0.123456789012345678901234")
        assertThat(projected("12.50")).isEqualTo("12.5")
        listOf("1E400", "\"1E400\"", "1E-400").forEach { assertThat(projected(it)).`as`(it).isNull() }
    }

    @Test
    fun `a minor-unit limit that does not fit a long is refused instead of wrapping`() {
        val wraps = BigDecimal.TWO.pow(Long.SIZE_BITS).add(BigDecimal.ONE).toPlainString()
        fun limits(monthly: String) =
            CustomerEdgeResource.parseLimits(mapper, """{"dailyLimitMinorUnits":1,"monthlyLimitMinorUnits":$monthly}""")
        assertThat(limits("5")).isEqualTo(1L to 5L)
        assertThat(limits(wraps)).isNull()
        val goal = edge.updateSavingsGoal(account, """{"name":"Trip","targetMinorUnits":$wraps}""")
        assertThat(goal.status).isEqualTo(BAD_REQUEST)
        assertThat(goal.entity.toString()).contains("targetMinorUnits")
    }

    @Test
    fun `a co-signer sees the amount of a held order larger than a payment may be`() {
        val held = mapper.readTree(
            """{"kind":"STANDING_ORDER","payload":{"amount":"90000000000000000.00","currency":"CZK"}}""",
        )
        assertThat(SigningPolicySummary.approvalSummary(held, SigningPolicySummary.Lang.EN))
            .contains("CZK 90,000,000,000,000,000")
    }

    private fun request(amount: String): Map<String, Any?> =
        mapOf("amount" to amount.trim('"'), "termMonths" to TERM_MONTHS)

    private companion object {
        const val BAD_REQUEST = 400
        const val ACCEPTED = 202
        const val TERM_MONTHS = 12

        /** Small enough to be harmless where the check is missing. */
        val OUTSIDE = listOf("1E400", "1E-400", "1E15", "1".repeat(31), "abc")
    }
}
