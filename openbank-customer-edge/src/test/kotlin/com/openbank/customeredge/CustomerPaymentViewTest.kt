// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerPaymentView
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.util.UUID

/** Every route that answers with a rail's own body shows the customer view of it (ADR-0374 D13). */
class CustomerPaymentViewTest {
    private val mapper = ObjectMapper()
    private val party = UUID.randomUUID()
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
                    """"schemeDispatchedAt":null,"version":3,"createdAt":"c"}""",
            ).build(),
        )
        assertThat(answer.entity).isEqualTo(
            """{"id":"p","status":"REJECTED","amount":120.00,"big":12345678901234567890.10,""" +
                """"rejectReason":null,"createdAt":"c"}""",
        )
        assertThat(answer.status).isEqualTo(CREATED)
        assertThat(answer.getHeaderString("X-Idempotency-Replayed")).isEqualTo("true")
    }

    @Test
    fun `a body that cannot be read is not passed on`() {
        val answer = CustomerPaymentView.of(mapper, Response.status(502).entity("<html>internal</html>").build())
        assertThat(answer.entity).isEqualTo("{}")
        assertThat(answer.status).isEqualTo(502)
    }

    @ParameterizedTest
    @ValueSource(strings = ["create-sepa", "read-sepa", "create-instant", "list-instant", "recall-instant", "swift"])
    fun `every route answers with the customer view`(route: String) {
        val edge = edge()
        val answer = when (route) {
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
        assertThat(shown).doesNotContain("AML_HOLD", "internal", "schemeDispatchedAt", "submittedAt")
    }

    @Test
    fun `a company signer does not see the rail's error text`() {
        val release = mapOf("status" to "RELEASE_FAILED", "railStatus" to 400, "error" to "rail answered 400: internal")
        assertThat(CustomerPaymentView.release(release))
            .isEqualTo(release + ("error" to CustomerPaymentView.NOT_CARRIED_OUT))
        assertThat(CustomerPaymentView.release(mapOf("status" to "RELEASED", "error" to null)))
            .containsEntry("error", null)

        val approval = mapper.createObjectNode().put("status", "RELEASE_FAILED").put("releaseError", "internal")
        CustomerPaymentView.approval(approval)
        assertThat(approval.path("releaseError").textValue()).isEqualTo(CustomerPaymentView.NOT_CARRIED_OUT)
    }

    private fun view(json: String): JsonNode =
        mapper.readTree(CustomerPaymentView.of(mapper, Response.ok(json).build()).entity as String)

    private fun body() = """{"debtorAccountId":"$account","amount":"120.00","currency":"EUR","bic":"COBADEFFXXX",""" +
        """"creditorIban":"DE89370400440532013000","creditorName":"Dodavatel"}"""

    private fun rejected() = """{"id":"$payment","paymentId":"$payment","status":"REJECTED",""" +
        """"debtorAccountId":"$account","debtorIban":"$iban","rejectReason":"AML_HOLD",""" +
        """"rejectionReason":"AML_HOLD","rejectDetail":"internal","schemeDispatchedAt":null,"submittedAt":"2026-01-05T12:00:00Z"}"""

    private fun edge(): CustomerEdgeResource {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            val url = firstArg<String>()
            when {
                url.endsWith("/debtor/$account") -> Response.ok("[${rejected()}]").build()

                url.endsWith("/accounts/$account") ->
                    Response.ok("""{"id":"$account","partyId":"$party","accountNumber":"$iban"}""").build()

                url.endsWith("/parties/$party") -> Response.ok("""{"legalName":"Jana"}""").build()

                url.endsWith("/$payment") -> Response.ok(rejected()).build()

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
            sepaPaymentServiceUrl = base
            sepaInstantServiceUrl = base
            swiftServiceUrl = base
            bankBic = "OPENCZPPXXX"
        }
    }

    private companion object {
        const val CREATED = 201
    }
}
