// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.application.port.out.BusinessSigningPort
import com.openbank.customeredge.application.port.out.SigningReply
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.BusinessPaymentApprovals
import com.openbank.customeredge.infrastructure.rest.CurrencyAmount
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** A SWIFT amount keeps one value, in the currency's own number of decimals, from the client to the rail. */
class SwiftCurrencyScaleTest {
    private val mapper = ObjectMapper()
    private val human = UUID.randomUUID()
    private val company = UUID.randomUUID()
    private val account = UUID.fromString("7a1c0000-0000-4000-8000-000000015724")
    private val approval = UUID.randomUUID()
    private val sca = UUID.randomUUID().toString()
    private val base = "http://127.0.0.1:1"
    private val clock = Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC)
    private val posts = mutableListOf<Pair<String, JsonNode>>()
    private val audited = mutableListOf<Map<String, String?>>()

    private val upstream = mockk<UpstreamClient> {
        every { get(any(), any()) } answers {
            val url = firstArg<String>()
            when {
                url.endsWith("/acting-for") ->
                    Response.ok("""[{"partyId":"$company","partyType":"COMPANY","status":"ACTIVE"}]""").build()

                url.endsWith("/accounts/$account") -> Response.ok(
                    """{"id":"$account","partyId":"$company","accountNumber":"CZ6508000000192000145399"}""",
                ).build()

                url.endsWith("/parties/$company") -> Response.ok("""{"legalName":"Firma s.r.o."}""").build()

                else -> Response.status(404).build()
            }
        }
        every { post(any(), any(), any(), any()) } answers {
            posts += firstArg<String>() to mapper.readTree(thirdArg<String>())
            Response.status(201).entity("""{"id":"pay-1","status":"RECEIVED"}""").build()
        }
    }
    private val audit = mockk<EdgeAuditPublisher>(relaxed = true) {
        every { emit(any(), any(), any(), any(), any(), any()) } answers { audited += arg<Map<String, String?>>(5) }
    }
    private val signing = mockk<BusinessSigningPort>(relaxed = true)

    private fun edge(required: Int): CustomerEdgeResource {
        every { signing.evaluate(company, any()) } returns SigningReply(200, """{"required":$required}""")
        return CustomerEdgeResource(
            upstream,
            audit,
            inMemoryPaymentSessionStore(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            clock,
        ).apply {
            partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
            actingForResolver = ActingForResolver(upstream, mapper, Clock.systemUTC(), base, true)
            requestHeaders = mockk { every { getHeaderString("X-Acting-For") } returns company.toString() }
            jwt = mockk {
                every { getClaim<String>("party_id") } returns human.toString()
                every { subject } returns human.toString()
            }
            objectMapper = mapper
            partyServiceUrl = base
            scaServiceUrl = base
            accountServiceUrl = base
            swiftServiceUrl = base
            bankBic = "OPENCZPPXXX"
            businessApprovals = approvals()
        }
    }

    private fun approvals() = BusinessPaymentApprovals(signing, upstream, mapper, audit, enforce = true)
        .apply { swiftServiceUrl = base }

    private fun body(amount: String, currency: String) =
        """{"debtorAccountId":"$account","amount":"$amount","currency":"$currency","bic":"COBADEFFXXX",""" +
            """"creditorIban":"DE89370400440532013000","creditorName":"Dodavatel","reference":"INV-7"}"""

    /** The same file is parsed by swift-service's own request type in its `CustomerEdgeExampleTest`. */
    @Test
    fun `the MT103 sent is the example swift-service parses`() {
        val examples = mapper.readTree(File("../openbank-swift-service/$EXAMPLES"))
        assertThat(examples.map { it.path("request").path("currency").asText() }).contains("EUR", "JPY", "KWD")
        examples.forEach { example ->
            val request = example.path("request")
            val amount = example.path("customerAmount").asText()
            val currency = request.path("currency").asText()
            posts.clear()
            audited.clear()

            val answer =
                edge(required = 1).createSwift(body(amount, currency), request.path("idempotencyKey").asText(), sca)

            assertThat(answer.status).`as`(currency).isEqualTo(CREATED)
            assertThat(sent("/api/v1/swift")).`as`(currency).isEqualTo(request)
            val approved = posts.single { it.first.endsWith("/consume") }.second.toString()
            assertThat(approved).contains("\"$amount\"").contains("\"$currency\"")
            assertThat(audited.last()).containsEntry("amount", amount).containsEntry("currency", currency)
        }
    }

    @Test
    fun `an amount or currency the rail cannot carry is refused before the hold and SCA`() {
        listOf(
            "10.009" to "EUR", "100.5" to "JPY", "1.2345" to "KWD", "0" to "EUR", "0.00" to "JPY", "-1" to "EUR",
            "10" to "XYZ", "10" to "XAU", "10" to "EURO",
        ).forEach { (amount, currency) ->
            val answer = edge(required = 2).createSwift(body(amount, currency), "idem", sca)
            assertThat(answer.status).`as`("$amount $currency").isEqualTo(BAD_REQUEST)
            assertThat(mapper.readTree(answer.entity.toString()).path("error").asText()).isNotBlank()
        }
        assertThat(posts).isEmpty()
        verify(exactly = 0) { signing.evaluate(any(), any()) }
        verify(exactly = 0) { signing.createApproval(any(), any()) }
    }

    @Test
    fun `trailing zeros do not change the value and a large amount is exact`() {
        fun minor(amount: String, currency: String) = CurrencyAmount.parse(amount, currency)?.minorUnits
        assertThat(minor("100.00", "JPY")).isEqualTo(100L)
        assertThat(minor("10.5000", "EUR")).isEqualTo(1050L)
        assertThat(minor("1E+3", "KWD")).isEqualTo(1_000_000L)
        assertThat(minor("999999999999999.999", "KWD")).isEqualTo(999_999_999_999_999_999L)
        assertThat(CurrencyAmount.parse("1", "jpy")?.currency).isEqualTo("JPY")
        // Four decimals: one digit more than a 64-bit count holds.
        assertThat(minor("999999999999999", "CLF")).isNull()
        assertThat(CurrencyAmount.roundDown(BigDecimal("158.99"), 0)).isEqualByComparingTo("158")
    }

    @Test
    fun `a held payment is approved, frozen and released with the same amount`() {
        val frozen = mutableListOf<String>()
        every { signing.createApproval(company, capture(frozen)) } returns
            SigningReply(CREATED, """{"id":"$approval","required":2}""")

        assertThat(edge(required = 2).createSwift(body("100", "JPY"), "idem", sca).status).isEqualTo(ACCEPTED)

        val payload = mapper.readTree(frozen.single()).path("payload")
        assertThat(payload.path("amount").asText()).isEqualTo("100")
        assertThat(payload.path("railRequest").path("amountMinorUnits").asLong()).isEqualTo(100L)
        verify { signing.evaluate(company, match { mapper.readTree(it).path("amount").asText() == "100" }) }
        assertThat(posts.map { it.first }).noneMatch { it.endsWith("/api/v1/swift") }

        assertThat(release(payload)).containsEntry("status", "RELEASED")
        assertThat(sent("/api/v1/swift")).isEqualTo(payload.path("railRequest"))
    }

    @Test
    fun `a frozen payment whose rail amount or currency is not the approved one is not released`() {
        fun payload(minor: String, railCurrency: String = "JPY") = mapper.readTree(
            """{"rail":"SWIFT","amount":"100","currency":"JPY",""" +
                """"railRequest":{"currency":"$railCurrency","amountMinorUnits":$minor}}""",
        )
        listOf(payload("10000"), payload("null"), payload("100", "EUR")).forEach {
            assertThat(release(it)).`as`(it.toString()).containsEntry("status", "RELEASE_FAILED")
        }
        assertThat(posts).isEmpty()
        verify(exactly = 3) { signing.releaseResult(company, approval, match { it.contains("\"ok\":false") }) }
        assertThat(release(payload("100"))).containsEntry("status", "RELEASED")
    }

    private fun release(payload: JsonNode): Map<String, Any?>? {
        every { signing.releaseClaim(company, approval, false) } returns SigningReply(200, """{"payload":$payload}""")
        return approvals().release(company, approval, domestic = false)
    }

    private fun sent(path: String): JsonNode = posts.single { it.first == "$base$path" }.second

    private companion object {
        const val EXAMPLES = "src/test/resources/contract-examples/customer-edge-mt103.json"
        const val CREATED = 201
        const val ACCEPTED = 202
        const val BAD_REQUEST = 400
    }
}
