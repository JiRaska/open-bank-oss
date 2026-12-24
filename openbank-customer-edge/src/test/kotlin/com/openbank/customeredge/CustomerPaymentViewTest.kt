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
import com.openbank.customeredge.infrastructure.rest.BusinessSigningHandlers
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerPaymentError
import com.openbank.customeredge.infrastructure.rest.CustomerPaymentView
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.util.UUID

/** Every route that answers with a rail's own body shows the customer view of it (ADR-0371 decision 7). */
class CustomerPaymentViewTest {
    private val mapper = ObjectMapper()
    private val party = UUID.randomUUID()
    private val company = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val payment = UUID.randomUUID()
    private val sca = UUID.randomUUID().toString()
    private val base = "http://127.0.0.1:1"
    private val iban = "CZ6508000000192000145399"

    /** Every reason the rails know today, then values nobody has listed. */
    @ParameterizedTest
    @CsvSource(
        "INSUFFICIENT_FUNDS, INSUFFICIENT_FUNDS",
        "INVALID_IBAN, INVALID_IBAN",
        "INVALID_BIC, INVALID_BIC",
        "INVALID_ACCOUNT_NUMBER, INVALID_ACCOUNT_NUMBER",
        "INVALID_BANK_CODE, INVALID_BANK_CODE",
        "BENEFICIARY_ACCOUNT_CLOSED, BENEFICIARY_ACCOUNT_CLOSED",
        "AMOUNT_LIMIT_EXCEEDED, AMOUNT_LIMIT_EXCEEDED",
        "TECHNICAL_ERROR, TECHNICAL_ERROR",
        "DECLINED, DECLINED",
        "ACCOUNT_CLOSED, DECLINED",
        "ACCOUNT_FROZEN, DECLINED",
        "AML_HOLD, DECLINED",
        "SANCTIONS_HIT, DECLINED",
        "SCREENING_UNAVAILABLE, DECLINED",
        "FRAUD_SUSPECTED, DECLINED",
        "DEBTOR_ACCOUNT_BLOCKED, DECLINED",
        "PAYMENT_NOT_EXECUTED, DECLINED",
        "scheme reject (pacs.002): RR04, DECLINED",
        "insufficient_funds, DECLINED",
        "A_REASON_ADDED_LATER, DECLINED",
    )
    fun `a reason is neutral unless it is listed`(reason: String, shown: String) {
        listOf("rejectReason", "rejectionReason", "statusReasonCode").forEach { field ->
            assertThat(view("""{"$field":"$reason"}""").path(field).textValue()).`as`(field).isEqualTo(shown)
            val nested = view("""{"data":[{"payment":{"$field":"$reason"}}]}""")
            assertThat(nested.findValue(field).textValue()).`as`("nested $field").isEqualTo(shown)
        }
    }

    @Test
    fun `details and processing fields are left out, everything else and the exact amount stay`() {
        val answer = CustomerPaymentView.of(
            mapper,
            Response.status(CREATED).header("X-Idempotency-Replayed", "true").entity(
                """{"id":"p","status":"REJECTED","amount":120.00,"big":12345678901234567890.10,""" +
                    """"rejectReason":null,"rejectDetail":"x","submittedAt":"a","updatedAt":"b","rawMt":"m",""" +
                    """"schemeDispatchedAt":null,"version":3,"aggregateRevision":4,"createdAt":"c"}""",
            ).build(),
        )
        assertThat(answer.entity).isEqualTo(
            """{"id":"p","status":"REJECTED","amount":120.00,"big":12345678901234567890.10,""" +
                """"rejectReason":null,"createdAt":"c"}""",
        )
        assertThat(answer.status).isEqualTo(CREATED)
        assertThat(answer.getHeaderString("X-Idempotency-Replayed")).isEqualTo("true")
    }

    @ParameterizedTest
    @ValueSource(strings = ["<html>internal</html>", "\"AML_HOLD\"", "42", "true", "null"])
    fun `a body that is not an object or an array is not passed on`(body: String) {
        listOf(OK, BAD_REQUEST, BAD_GATEWAY).forEach { status ->
            val answer = CustomerPaymentView.of(mapper, Response.status(status).entity(body).build())
            assertThat(answer.entity).isEqualTo("{}")
            assertThat(answer.status).isEqualTo(status)
        }
    }

    @Test
    fun `a refused request keeps its validation errors and nothing that is not listed`() {
        val answer = """{"type":"urn:x","title":"t","code":"VALIDATION_ERROR","error":"VALIDATION_ERROR",""" +
            """"status":400,"message":"Validation failed","detail":"creditorIban is invalid","details":[""" +
            """{"field":"creditorIban","message":"is invalid","rejectedValue":"Blocked Street 1"}],"extra":"x"}"""
        assertThat(mapper.readTree(error(BAD_REQUEST, answer))).isEqualTo(
            mapper.readTree(
                """{"code":"VALIDATION_ERROR","error":"VALIDATION_ERROR","status":400,""" +
                    """"message":"Validation failed","detail":"creditorIban is invalid","details":[""" +
                    """{"field":"creditorIban","message":"is invalid","rejectedValue":"Blocked Street 1"}]}""",
            ),
        )
        assertThat(view(answer).has("detail") || view(answer).has("details")).isFalse()
    }

    /** The same word in every spelling, and one no list of words would catch outside a 400. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "payment rejected: AML_HOLD", "payment rejected: amlHold", "payment is on hold", "accountFrozen for payer",
            "Sanctions screening is pending", "a fraud check failed", "the payer is subject to enforcement",
            "payment rejected: A_REASON_ADDED_LATER",
        ],
    )
    fun `no error text says why the bank refused`(text: String) {
        val body = """{"code":"CONFLICT","message":"$text","detail":"$text","title":"$text","rejectDetail":"$text",""" +
            """"details":[{"field":"status","message":"$text"},"$text"]}"""
        listOf(BAD_REQUEST, CONFLICT).forEach { status ->
            assertThat(error(status, body)).doesNotContain(text).contains("CONFLICT", CustomerPaymentError.NOT_ACCEPTED)
        }
        // After a server error the payment may exist.
        assertThat(mapper.readTree(error(BAD_GATEWAY, body)).path("message").textValue())
            .isEqualTo(CustomerPaymentError.NO_ANSWER)
        // Outside a 400 a sentence is not shown whatever it says.
        assertThat(error(CONFLICT, """{"message":"ask your branch about this payer"}""")).doesNotContain("branch")
    }

    @ParameterizedTest
    @ValueSource(strings = ["SANCTIONS_HIT", "ACCOUNT_FROZEN", "amlHold", "blocked", "A_CODE_ADDED_LATER"])
    fun `a code that is not listed is neutral`(code: String) {
        assertThat(error(CONFLICT, """{"code":"$code","error":"$code"}"""))
            .isEqualTo("""{"code":"DECLINED","error":"DECLINED"}""")
        assertThat(error(BAD_REQUEST, """{"error":"$code"}""")).isEqualTo("""{"error":"DECLINED"}""")
    }

    @Test
    fun `the edge's own answer about an uncertain payment is not rewritten`() {
        val body = """{"error":"We could not confirm the payment.","code":"PAYMENT_STATUS_UNKNOWN"}"""
        assertThat(error(503, body)).isEqualTo(body)
    }

    @ParameterizedTest
    @CsvSource("EUR, 12050, 120.50", "JPY, 120, 120", "KWD, 120500, 120.500")
    fun `a SWIFT status has named fields and the exact amount`(currency: String, minor: Long, amount: String) {
        val answer = edge(swift(account, currency, minor)).getSwiftPaymentStatus(payment.toString())
        assertThat(answer.status).isEqualTo(OK)
        assertThat(mapper.readTree(answer.entity as String)).isEqualTo(
            mapper.readTree(
                """{"id":"$payment","status":"REJECTED","currency":"$currency","createdAt":"2026-01-05T12:00:00Z",""" +
                    """"amount":"$amount","rejectReason":"DECLINED"}""",
            ),
        )
    }

    @Test
    fun `a SWIFT payment that is not the caller's is not found`() {
        val foreign = UUID.randomUUID()
        val answers = listOf(
            edge(swift(foreign, "EUR", 1)).getSwiftPaymentStatus(payment.toString()),
            edge(swift(null, "EUR", 1)).getSwiftPaymentStatus(payment.toString()),
            edge(swift(account, "EUR", 1).replace("MT103", "MT202")).getSwiftPaymentStatus(payment.toString()),
            edge(swift(account, "EUR", 1)).getSwiftPaymentStatus(UUID.randomUUID().toString()),
            edge(swift(account, "EUR", 1)).getSwiftPaymentStatus("not-a-uuid"),
        )
        assertThat(answers.map { it.status }).containsOnly(NOT_FOUND)
        assertThat(answers.map { it.entity }.toSet()).hasSize(1)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "create-domestic", "read-domestic", "create-sepa", "read-sepa", "create-instant", "list-instant",
            "recall-instant", "swift",
        ],
    )
    fun `every route answers with the customer view`(route: String) {
        val edge = edge()
        val answer = when (route) {
            "create-domestic" -> edge.createDomesticPayment(domesticBody(), "k", sca)
            "read-domestic" -> edge.getDomesticPaymentStatus(payment.toString())
            "create-sepa" -> edge.createSepaPayment(body(), "k", sca)
            "read-sepa" -> edge.getSepaPaymentStatus(payment.toString())
            "create-instant" -> edge.createSepaInstant(body(), "k", sca)
            "list-instant" -> edge.listSepaInstant(account)
            "recall-instant" -> edge.recallSepaInstant(payment, account, "{}")
            else -> edge.createSwift(body(), "k", sca)
        }
        assertThat(answer.statusInfo.family).isEqualTo(Response.Status.Family.SUCCESSFUL)
        val shown = answer.entity as String
        // Control: the rail's answer really was the source of this one.
        assertThat(shown).contains(payment.toString(), "REJECTED", "\"DECLINED\"")
        assertThat(shown).doesNotContain(
            "AML_HOLD",
            "internal",
            "schemeDispatchedAt",
            "submittedAt",
            "updatedAt",
            "aggregateRevision",
        )
    }

    /** Each route on its own, so that a route which stops using the view fails here. */
    @ParameterizedTest
    @ValueSource(strings = ["list", "detail", "sign"])
    fun `a company signer does not see the rail's error text`(route: String) {
        val approvalId = UUID.randomUUID()
        val failed = approval(approvalId, "RELEASE_FAILED", ""","releaseError":"internal AML_HOLD"""")
        val signing = mockk<BusinessSigningPort> {
            every { approvals(company, any(), any()) } returns SigningReply(OK, "[$failed]")
            every { approval(company, approvalId) } returns
                SigningReply(OK, if (route == "sign") approval(approvalId, "PENDING", "") else failed)
            every { sign(company, approvalId, party, any()) } returns
                SigningReply(OK, approval(approvalId, "APPROVED", ""))
            every { releaseClaim(company, approvalId, false) } returns
                SigningReply(OK, """{"claimToken":"t","payload":{"rail":"SEPA","railRequest":{"type":"SCT"}}}""")
            every { releaseResult(company, approvalId, any()) } returns SigningReply(OK, "{}")
        }
        val handlers = signingHandlers(signing)
        val answer = when (route) {
            "list" -> handlers.listApprovals(company.toString(), "DONE", null)
            "detail" -> handlers.approval(company.toString(), null, approvalId.toString())
            else -> handlers.sign(company.toString(), sca, null, approvalId.toString())
        }

        assertThat(answer.status).isEqualTo(OK)
        assertThat(answer.entity as String)
            .contains("RELEASE_FAILED", CustomerPaymentView.NOT_CARRIED_OUT)
            .doesNotContain("AML_HOLD", "internal", "rail answered")
        if (route == "sign") {
            // Control: the approval record keeps what the rail said.
            verify { signing.releaseResult(company, approvalId, match { "AML_HOLD" in it }) }
        }
    }

    private fun approval(id: UUID, status: String, more: String) =
        """{"id":"$id","status":"$status","kind":"PAYMENT","initiatorPartyId":"${UUID.randomUUID()}",""" +
            """"payload":{"rail":"SEPA"},"eligibleSignerIds":["$party"],"signatures":[]$more}"""

    private fun signingHandlers(signing: BusinessSigningPort): BusinessSigningHandlers {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            if (firstArg<String>().endsWith("/acting-for")) {
                Response.ok("""[{"partyId":"$company","partyType":"COMPANY","status":"ACTIVE"}]""").build()
            } else {
                Response.ok("""{"legalName":"Jana"}""").build()
            }
        }
        every { upstream.post(any(), any(), any(), any()) } returns
            Response.status(CONFLICT).entity("""{"error":"internal AML_HOLD"}""").build()
        val audit = mockk<EdgeAuditPublisher>(relaxed = true)
        val releases = BusinessPaymentApprovals(signing, upstream, mapper, audit, enforce = true).apply {
            sepaPaymentServiceUrl = base
        }
        return BusinessSigningHandlers(
            signing,
            releases,
            mockk { every { resolve(any()) } answers { firstArg() } },
            ActingForResolver(upstream, mapper, Clock.systemUTC(), base, true),
            upstream,
            audit,
        ).apply {
            jwt = mockk {
                every { getClaim<String>("party_id") } returns party.toString()
                every { subject } returns party.toString()
            }
            objectMapper = mapper
            partyServiceUrl = base
        }
    }

    private fun view(json: String): JsonNode =
        mapper.readTree(CustomerPaymentView.of(mapper, Response.ok(json).build()).entity as String)

    private fun body() = """{"debtorAccountId":"$account","amount":"120.00","currency":"EUR","bic":"COBADEFFXXX",""" +
        """"creditorIban":"DE89370400440532013000","creditorName":"Dodavatel"}"""

    private fun domesticBody() = """{"debtorAccountId":"$account","amount":"120.00","currency":"CZK",""" +
        """"creditorAccountNumber":"123456789/0800","creditorName":"Dodavatel"}"""

    private fun rejected() = """{"id":"$payment","paymentId":"$payment","status":"REJECTED",""" +
        """"debtorAccountId":"$account","debtorIban":"$iban","rejectReason":"AML_HOLD",""" +
        """"rejectionReason":"AML_HOLD","rejectDetail":"internal","schemeDispatchedAt":null,""" +
        """"submittedAt":"2026-01-05T12:00:00Z","updatedAt":"2026-01-05T12:00:01Z","aggregateRevision":3}"""

    private fun error(status: Int, body: String): String =
        CustomerPaymentView.of(mapper, Response.status(status).entity(body).build()).entity as String

    private fun swift(debtor: UUID?, currency: String, minor: Long) =
        """{"id":"$payment","messageType":"MT103","status":"REJECTED","currency":"$currency",""" +
            """"amountMinorUnits":$minor,"orderingCustomerAccountId":${debtor?.let { "\"$it\"" }},""" +
            """"rejectionReason":"internal","rawMt":"internal","createdAt":"2026-01-05T12:00:00Z","version":3}"""

    private fun edge(read: String = rejected()): CustomerEdgeResource {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            val url = firstArg<String>()
            when {
                url.endsWith("/debtor/$account") -> Response.ok("[${rejected()}]").build()

                url.endsWith("/accounts/$account") ->
                    Response.ok("""{"id":"$account","partyId":"$party","accountNumber":"$iban"}""").build()

                url.endsWith("/parties/$party") -> Response.ok("""{"legalName":"Jana"}""").build()

                url.endsWith("/$payment") -> Response.ok(read).build()

                else -> Response.status(404).build()
            }
        }
        every { upstream.post(any(), any(), any(), any()) } answers {
            Response.status(CREATED).entity(rejected()).build()
        }
        every { upstream.post(any(), any(), any(), any(), any()) } returns Response.ok(rejected()).build()
        return CustomerEdgeResource(
            upstream,
            mockk<EdgeAuditPublisher>(relaxed = true),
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
            partyServiceUrl = base
            scaServiceUrl = base
            accountServiceUrl = base
            domesticPaymentServiceUrl = base
            sepaPaymentServiceUrl = base
            sepaInstantServiceUrl = base
            swiftServiceUrl = base
            bankBic = "OPENCZPPXXX"
        }
    }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val BAD_REQUEST = 400
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val BAD_GATEWAY = 502
    }
}
