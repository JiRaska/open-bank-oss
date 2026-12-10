// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.delegation.infrastructure.messaging.PaymentProposalEventJackson
import com.openbank.libs.fincrime.FraudVerdict
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class PaymentProposalApprovedFraudEvidenceTest {

    private val mapper = ObjectMapper().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .also(PaymentProposalEventJackson::register)

    private fun event(evidence: ProposalFraudEvidence?) = PaymentProposalEvents.forStatus(
        status = PaymentProposalStatus.APPROVED,
        aggregateId = UUID.randomUUID(),
        partyId = UUID.randomUUID(),
        grantId = UUID.randomUUID(),
        mcpClientId = "client-a",
        revision = 1,
        operationType = PaymentProposalOperationType.SEPA_PAYMENT,
        amount = "12.00",
        currency = "EUR",
        payloadSha256 = "a".repeat(64),
        expiresAt = OffsetDateTime.of(2026, 12, 8, 11, 0, 0, 0, ZoneOffset.UTC),
        executedPaymentId = null,
        occurredAt = Instant.parse("2026-12-08T10:00:00Z"),
        fraudEvidence = evidence,
    )

    @Test
    fun `approved event carries optional minimised evidence`() {
        val evidence = ProposalFraudEvidence.Assessed(
            FraudVerdict.ALLOW,
            "v4",
            FraudVerdict.CHALLENGE,
            40,
            listOf("NEW_PAYEE", "PROPOSAL_BURST"),
            "mcp-channel-rules-v1",
        )

        val json = mapper.writeValueAsString(event(evidence))
        val wire = mapper.readTree(json)

        assertThat(wire["fraudEvidence"]["status"].asText()).isEqualTo("ASSESSED")
        assertThat(wire["fraudEvidence"]["verdict"].asText()).isEqualTo("ALLOW")
        assertThat(wire["fraudEvidence"]["ruleVersion"].asText()).isEqualTo("v4")
        assertThat(wire["fraudEvidence"]["shadowVerdict"].asText()).isEqualTo("CHALLENGE")
        assertThat(wire["fraudEvidence"]["shadowReasons"].map { it.asText() })
            .containsExactly("NEW_PAYEE", "PROPOSAL_BURST")
        assertThat(wire["fraudEvidence"].has("partyId")).isFalse()
        assertThat(wire["fraudEvidence"].has("amount")).isFalse()
        assertThat(wire["fraudEvidence"].has("proposalId")).isFalse()
        assertThat(json).doesNotContain("creditorIban").doesNotContain("reference")
    }

    @Test
    fun `unavailable evidence records its cause without a fabricated verdict`() {
        val evidence = ProposalFraudEvidence.Unavailable(
            ProposalFraudEvidence.UnavailableCause.MALFORMED_RESPONSE,
        )

        val wire = mapper.readTree(mapper.writeValueAsString(event(evidence)))

        assertThat(wire["fraudEvidence"]["status"].asText()).isEqualTo("VERDICT_UNAVAILABLE")
        assertThat(wire["fraudEvidence"]["unavailableCause"].asText()).isEqualTo("MALFORMED_RESPONSE")
        assertThat(wire["fraudEvidence"].has("verdict")).isFalse()
        assertThat(wire["fraudEvidence"].has("shadowVerdict")).isFalse()
    }

    @Test
    fun `legacy approved event remains valid without evidence`() {
        val wire = mapper.readTree(mapper.writeValueAsString(event(null)))

        assertThat(wire.has("fraudEvidence")).isFalse()
        assertThat(wire["status"].asText()).isEqualTo("APPROVED")
        assertThat(wire["version"].asLong()).isEqualTo(1)
    }
}
