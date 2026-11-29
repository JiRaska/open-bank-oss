// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class CustomerMcpProposalTest {
    private val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val party = UUID.fromString("22222222-2222-4222-8222-222222222222")

    private val now = java.time.OffsetDateTime.parse("2026-11-19T10:00:00Z")

    private fun proposal(
        status: String = "PENDING",
        amount: String = "1250.50",
        hash: String = VECTOR,
        expiresAt: java.time.OffsetDateTime = now.plusHours(1),
    ) = CustomerMcpProposal(
        id, party, status, "mcp-hosted-reference", "DOMESTIC_PAYMENT",
        UUID.fromString("33333333-3333-4333-8333-333333333333"), "CZ6508000000192000145399",
        "Elektrárna Praha a.s.", amount, "CZK", "Faktura 2026-11", hash, "mcp-proposal:$id",
        expiresAt,
    )

    @Test
    fun `canonical hash equals delegation-service's pinned vector (PaymentProposalTest)`() {
        assertThat(proposal().canonicalSha256()).isEqualTo(VECTOR)
    }

    @Test
    fun `a pending proposal with the matching hash may be approved`() {
        assertThat(proposal().refusalFor(party, VECTOR, now)).isNull()
    }

    @Test
    fun `mismatched supplied hash is refused before SCA`() {
        assertThat(proposal().refusalFor(party, "a".repeat(64), now)).isEqualTo("PROPOSAL_HASH_MISMATCH")
    }

    @Test
    fun `a store response whose instruction does not match its hash is refused`() {
        assertThat(proposal(amount = "9999.00").refusalFor(party, VECTOR, now)).isEqualTo("PROPOSAL_HASH_INVALID")
    }

    @Test
    fun `another party's proposal and a non-pending one are refused`() {
        assertThat(proposal().refusalFor(UUID.randomUUID(), VECTOR, now)).isEqualTo("PROPOSAL_NOT_FOUND")
        // APPROVED with no payment yet is the retry of a payment that failed after approval.
        assertThat(proposal(status = "APPROVED").refusalFor(party, VECTOR, now)).isNull()
        assertThat(proposal(status = "APPROVED").copy(executedPaymentId = "p").refusalFor(party, VECTOR, now))
            .isEqualTo("PROPOSAL_NOT_PENDING")
        assertThat(proposal(status = "EXECUTED").refusalFor(party, VECTOR, now)).isEqualTo("PROPOSAL_NOT_PENDING")
    }

    @Test
    fun `a PENDING proposal at or past expiresAt is refused by the edge clock`() {
        assertThat(proposal(expiresAt = now).refusalFor(party, VECTOR, now)).isEqualTo("PROPOSAL_EXPIRED")
        assertThat(
            proposal(expiresAt = now.minusSeconds(1)).refusalFor(party, VECTOR, now),
        ).isEqualTo("PROPOSAL_EXPIRED")
    }

    @Test
    fun `unpaired surrogates, private-use and unassigned code points are unsafe`() {
        for (bad in listOf("a\uD800b", "a\uE000b", "a\u0378b", "Pay\u202Eeman")) {
            assertThat(CustomerMcpProposal.safeText(bad)).isFalse()
        }
        assertThat(CustomerMcpProposal.safeText("Elektrárna Praha a.s.")).isTrue()
    }

    @Test
    fun `a malformed amount is PROPOSAL_HASH_INVALID, not an exception`() {
        assertThat(proposal(amount = "1.234").refusalFor(party, VECTOR, now)).isEqualTo("PROPOSAL_HASH_INVALID")
    }

    @Test
    fun `the payment body is built only from the stored instruction`() {
        val body = ObjectMapper().readTree(proposal().domesticBody(ObjectMapper()))
        assertThat(body.path("amount").asText()).isEqualTo("1250.50")
        assertThat(body.path("creditorAccountNumber").asText()).isEqualTo("CZ6508000000192000145399")
        assertThat(body.has("scaExemption")).isFalse()
    }

    @Test
    fun `ordinary Czech BBAN and an assistant Czech IBAN resolve to the same domestic destination`() {
        val mapper = ObjectMapper()
        val app = BankPaymentDraft.Destination.Domestic("19-2000145399/0800")
        val body = mapper.readTree(proposal().domesticBody(mapper))
        val assistant = BankPaymentDraft.Destination.Domestic(body.path("creditorAccountNumber").asText())
        assertThat(assistant.bban()).isEqualTo(app.bban()).isEqualTo("19-2000145399" to "0800")
        assertThat(body.path("amount").asText()).isEqualTo("1250.50")
    }

    @Test
    fun `ordinary app and stored assistant instructions prepare the same SEPA request`() {
        val mapper = ObjectMapper()
        val proposal = proposal().copy(
            operationType = "SEPA_PAYMENT",
            currency = "EUR",
            creditorIban = "DE89370400440532013000",
        )
        val appBody = mapper.writeValueAsString(
            mapOf(
                "amount" to java.math.BigDecimal("1250.50"),
                "creditorIban" to proposal.creditorIban,
                "creditorName" to proposal.creditorName,
                "reference" to proposal.reference,
            ),
        )

        fun prepared(body: String) = CustomerEdgeResource.buildSepaRequest(
            mapper,
            body,
            proposal.debtorAccountId.toString(),
            "CZ6508000000192000145399",
            "Synthetic payer",
        )

        val app = mapper.readTree(requireNotNull(prepared(appBody))) as com.fasterxml.jackson.databind.node.ObjectNode
        val assistant = mapper.readTree(requireNotNull(prepared(proposal.sepaBody(mapper))))
            as com.fasterxml.jackson.databind.node.ObjectNode
        assertThat(assistant.remove("amount").decimalValue()).isEqualByComparingTo(app.remove("amount").decimalValue())
        assertThat(assistant).isEqualTo(app)
    }

    @Test
    fun `the own transfer uses the delegation hash and rejects a changed destination`() {
        val expected = "24756560c05e43b87cf8916a9556259da5a1b3f047dbc38390f938b02f50e856"
        val transfer = proposal(amount = "250.00", hash = expected).copy(
            operationType = CustomerMcpProposal.OWN_ACCOUNT_TRANSFER,
            creditorIban = "",
            creditorName = "",
            reference = null,
            destinationAccountId = UUID.fromString("44444444-4444-4444-8444-444444444444"),
        )
        assertThat(transfer.canonicalSha256()).isEqualTo(expected)
        assertThat(transfer.refusalFor(party, expected, now)).isNull()
        assertThat(transfer.copy(destinationAccountId = UUID.randomUUID()).refusalFor(party, expected, now))
            .isEqualTo("PROPOSAL_HASH_INVALID")
    }

    private companion object {
        const val VECTOR = "a6dc945bf55dbb394354af807887bb5e71ff75f3743bd9ee5f2d31d161c46ff5"
    }
}
