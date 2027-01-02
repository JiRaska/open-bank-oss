// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.customeredge.application.port.out.BusinessSigningPort
import com.openbank.customeredge.application.port.out.SigningReply
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.BusinessPaymentApprovals
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.PayeeVerification
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.util.UUID

/**
 * The payment routes around the payee verification (#15759), with every upstream mocked: which
 * answer from sca-service opens the gate, which amounts are refused before anything is asked or
 * spent, and what the audit trail says at each step.
 */
class PayeeVerificationGateTest {
    private val human = UUID.randomUUID()
    private val company = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val target = UUID.randomUUID()
    private val challenge = UUID.randomUUID().toString()
    private val base = "http://127.0.0.1:1"
    private val json = ObjectMapper()

    private data class Audited(val type: String, val result: String, val details: Map<String, String?>)

    private val posts = mutableListOf<Pair<String, String>>()
    private val audited = mutableListOf<Audited>()
    private var consumed = """{"status":"COMPLETED","purpose":"APPROVAL"}"""
    private var vop: Response = Response.ok("""{"status":"match"}""").build()

    private val audit = mockk<EdgeAuditPublisher> {
        every { emit(any(), any(), any(), any(), any(), any()) } answers {
            audited += Audited(firstArg(), arg(3), arg(5))
        }
    }

    private fun upstream(owner: UUID) = mockk<UpstreamClient>().also { u ->
        every { u.get(any(), any()) } answers {
            val url = firstArg<String>()
            when {
                url.endsWith("/acting-for") ->
                    Response.ok("""[{"partyId":"$company","partyType":"COMPANY","status":"ACTIVE"}]""").build()
                url.contains("/accounts/") -> Response.ok(
                    """{"id":"$account","partyId":"$owner","accountNumber":"CZ6508000000192000145399"}""",
                ).build()
                url.contains("/parties/") -> Response.ok("""{"legalName":"Jana"}""").build()
                else -> Response.status(404).build()
            }
        }
        every { u.postWithin(any(), any(), any(), any()) } answers { vop }
        every { u.post(any(), any(), any(), any()) } answers {
            val url = firstArg<String>()
            posts += url.removePrefix(base) to thirdArg()
            if (url.endsWith("/consume")) {
                Response.ok(consumed).build()
            } else {
                Response.status(201).entity("""{"id":"pay-1","status":"RECEIVED"}""").build()
            }
        }
    }

    private fun edge(enforce: Boolean = true, firm: Boolean = false): CustomerEdgeResource {
        val up = upstream(if (firm) company else human)
        return CustomerEdgeResource(
            up,
            audit,
            inMemoryPaymentSessionStore(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            Clock.systemUTC(),
        ).apply {
            partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
            jwt = mockk {
                every { getClaim<String>("party_id") } returns human.toString()
                every { subject } returns human.toString()
            }
            objectMapper = json
            partyServiceUrl = base
            scaServiceUrl = base
            accountServiceUrl = base
            transactionServiceUrl = base
            domesticPaymentServiceUrl = base
            sepaPaymentServiceUrl = base
            sepaInstantServiceUrl = base
            swiftServiceUrl = base
            bankBic = "OPENCZPPXXX"
            payeeVerification = PayeeVerification(up, audit, SimpleMeterRegistry(), base, enforce, 4000)
            if (firm) {
                actingForResolver = ActingForResolver(up, json, Clock.systemUTC(), base, true)
                requestHeaders = mockk { every { getHeaderString("X-Acting-For") } returns company.toString() }
                val signing = mockk<BusinessSigningPort> {
                    every { evaluate(company, any()) } returns SigningReply(200, """{"required":2}""")
                    every { createApproval(company, any()) } returns
                        SigningReply(201, """{"id":"${UUID.randomUUID()}","required":2}""")
                }
                businessApprovals = BusinessPaymentApprovals(signing, up, json, audit, enforce = true)
            }
        }
    }

    /** [amount] is raw JSON: a quoted string or a number. */
    private fun sepa(amount: String = "\"120.00\"") =
        """{"debtorAccountId":"$account","amount":$amount,"currency":"EUR","bic":"COBADEFFXXX",""" +
            """"creditorIban":"DE89370400440532013000","creditorName":"Erika Mustermann"}"""

    private fun body(response: Response): JsonNode = json.readTree(response.entity as String)
    private fun rails() = posts.map { it.first }.filterNot { it.endsWith("/consume") }
    private fun audits(type: String) = audited.filter { it.type == type }

    @Test
    fun `control - an approval challenge releases both payments`() {
        assertThat(edge().createSepaPayment(sepa(), "k", challenge).status).isEqualTo(201)
        assertThat(edge().createSepaInstant(sepa(), "k", challenge).status).isEqualTo(201)
        assertThat(rails()).containsExactly("/api/v1/sepa-payments", "/api/v1/sepa-instant")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"status":"COMPLETED","purpose":"PAYMENT"}""",
            """{"status":"COMPLETED","purpose":"approval"}""",
            """{"status":"COMPLETED"}""",
            "not-json",
        ],
    )
    fun `only an approval challenge covers a payee verification`(answer: String) {
        consumed = answer
        listOf(
            edge().createSepaPayment(sepa(), "k", challenge),
            edge().createSepaInstant(sepa(), "k", challenge),
        ).forEach {
            assertThat(it.status).isEqualTo(403)
            assertThat(body(it).path("code").asText()).isEqualTo("SCA_REJECTED")
        }
        assertThat(rails()).isEmpty()
        assertThat(audits("CUSTOMER_PAYMENT_REFUSED")).hasSize(2).allMatch { it.result == "DENIED" }
    }

    @Test
    fun `with the switch off an ordinary payment challenge is enough, as before`() {
        consumed = """{"status":"COMPLETED","purpose":"PAYMENT"}"""
        assertThat(edge(enforce = false).createSepaPayment(sepa(), "k", challenge).status).isEqualTo(201)
        assertThat(edge(enforce = false).createSepaInstant(sepa(), "k", challenge).status).isEqualTo(201)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "\"1E+2000\"",
            "\"1E-2000\"",
            "\"0E+2000\"",
            "\"1234567890123456789\"",
            "\"1.0000000000000000000000000000001\"",
            "\"abc\"",
            "1E+300",
        ],
    )
    fun `an amount out of range is refused on every money route before anything is asked or spent`(amount: String) {
        val domestic = """{"debtorAccountId":"$account","amount":$amount,"currency":"CZK",""" +
            """"creditorAccountNumber":"123456789/0800","creditorName":"D"}"""
        val transfer = """{"sourceAccountId":"$account","targetAccountId":"$target","amount":$amount}"""
        val exchange = """{"toCurrency":"EUR","amount":$amount}"""
        val answers = mapOf(
            "sepa" to edge().createSepaPayment(sepa(amount), "k", challenge),
            "instant" to edge().createSepaInstant(sepa(amount), "k", challenge),
            "swift" to edge().createSwift(sepa(amount), "k", challenge),
            "domestic" to edge().createDomesticPayment(domestic, "k", challenge),
            "transfer" to edge().createTransfer(transfer, "k"),
            "exchange" to edge().exchangePocket(account, "CZK", exchange, "k"),
        )
        assertThat(answers.mapValues { it.value.status }.filterValues { it != 400 }).isEmpty()
        assertThat(posts).isEmpty()
        assertThat(audited).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["\"10.999\"", "\"999999999999999999\""])
    fun `a SWIFT amount that has no exact value in minor units is refused before authentication`(amount: String) {
        assertThat(edge().createSwift(sepa(amount), "k", challenge).status).isEqualTo(400)
        assertThat(posts).isEmpty()
    }

    @Test
    fun `control - a SWIFT amount reaches the rail in minor units`() {
        assertThat(edge().createSwift(sepa("\"120.50\""), "k", challenge).status).isEqualTo(201)
        assertThat(json.readTree(posts.last().second).path("amountMinorUnits").asLong()).isEqualTo(12050)
    }

    @Test
    fun `payee details the bank cannot read are the customer's to correct, not an outage to confirm`() {
        vop = Response.status(400).entity("""{"error":"creditorIban check digits"}""").build()
        listOf(null, "unavailable").forEach { confirmation ->
            val request = (json.readTree(sepa()) as ObjectNode)
                .apply { confirmation?.let { put("payeeConfirmation", it) } }.toString()
            listOf(
                edge().createSepaPayment(request, "k", challenge),
                edge().createSepaInstant(request, "k", challenge),
            ).forEach {
                assertThat(it.status).isEqualTo(400)
                assertThat(body(it).path("code").asText()).isEqualTo("PAYEE_DETAILS_INVALID")
                assertThat(body(it).has("scaLinking")).isFalse()
                // The upstream's own text is not forwarded.
                assertThat(it.entity as String).doesNotContain("check digits")
            }
        }
        assertThat(posts).isEmpty()
        assertThat(audits("CUSTOMER_PAYEE_VERIFICATION")).hasSize(4).allMatch { it.result == "DENIED" }
    }

    @Test
    fun `nothing is recorded as a success before the customer authenticated`() {
        assertThat(edge().createSepaPayment(sepa(), "k", null).status).isEqualTo(403)
        assertThat(audited.map { it.result }).isNotEmpty().doesNotContain("SUCCESS")
        // The refusal says which check it belongs to.
        val check = audits("CUSTOMER_PAYEE_VERIFICATION").single().details
        val refusal = audits("CUSTOMER_PAYMENT_REFUSED").single().details
        assertThat(refusal["payeeVerification"]).isEqualTo("match")
        assertThat(refusal["payeeVerificationSha256"]).isNotNull().isEqualTo(check["payeeVerificationSha256"])
    }

    @Test
    fun `a held company payment records what was verified and which challenge covered it`() {
        vop = Response.ok("""{"status":"no_match"}""").build()
        val request = sepa().dropLast(1) + ""","payeeConfirmation":"no_match"}"""

        assertThat(edge(firm = true).createSepaPayment(request, "k", challenge).status).isEqualTo(202)

        val check = audits("CUSTOMER_PAYEE_VERIFICATION").single().details
        val held = audits("CUSTOMER_PAYMENT_HELD").single()
        assertThat(held.details)
            .containsEntry("payeeVerification", "no_match")
            .containsEntry("scaChallengeId", challenge)
        assertThat(held.details["payeeVerificationSha256"]).isNotNull().isEqualTo(check["payeeVerificationSha256"])
        assertThat(rails()).isEmpty()
    }

    @Test
    fun `a held payment without a verification names the challenge and no outcome`() {
        assertThat(edge(enforce = false, firm = true).createSepaPayment(sepa(), "k", challenge).status).isEqualTo(202)
        assertThat(audits("CUSTOMER_PAYMENT_HELD").single().details)
            .containsEntry("scaChallengeId", challenge)
            .containsEntry("payeeVerification", null)
            .containsEntry("payeeVerificationSha256", null)
    }
}
