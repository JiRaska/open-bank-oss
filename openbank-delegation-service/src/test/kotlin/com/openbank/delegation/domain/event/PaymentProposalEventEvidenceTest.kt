// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.libs.domain.event.DomainEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class PaymentProposalEventEvidenceTest {
    private val mapper = ObjectMapper()
        .registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val proposalId = UUID.fromString("00000000-0000-0000-0000-000000000501")
    private val partyId = UUID.fromString("00000000-0000-0000-0000-000000000502")
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000503")
    private val paymentId = UUID.fromString("00000000-0000-0000-0000-000000000504")
    private val debtorAccountId = UUID.fromString("00000000-0000-0000-0000-000000000505")
    private val occurredAt = Instant.parse("2026-11-29T09:00:00Z")
    private val expiresAt = OffsetDateTime.ofInstant(occurredAt.plusSeconds(300), ZoneOffset.UTC)
    private val payload = PaymentProposalPayload(
        operationType = PaymentProposalOperationType.DOMESTIC_PAYMENT,
        debtorAccountId = debtorAccountId,
        creditorIban = "CZ6508000000192000145399",
        creditorName = "Example Payee",
        amount = BigDecimal("125.50"),
        currency = "CZK",
        reference = "invoice-42",
    )
    private val payloadSha256 = PaymentProposal.canonicalSha256(proposalId, partyId, payload)

    private fun eventFor(status: PaymentProposalStatus): DomainEvent = PaymentProposalEvents.forStatus(
        status = status,
        aggregateId = proposalId,
        partyId = partyId,
        grantId = grantId,
        mcpClientId = "connected-banking-client",
        revision = 7,
        operationType = PaymentProposalOperationType.DOMESTIC_PAYMENT,
        amount = "125.50",
        currency = "CZK",
        payloadSha256 = payloadSha256,
        expiresAt = expiresAt,
        executedPaymentId = paymentId,
        occurredAt = occurredAt,
    )

    @Test
    fun `every proposal status selects its own event type without losing evidence fields`() {
        val expectedTypes = mapOf(
            PaymentProposalStatus.PENDING to PaymentProposalCreated.EVENT_TYPE,
            PaymentProposalStatus.APPROVED to PaymentProposalApproved.EVENT_TYPE,
            PaymentProposalStatus.REJECTED to PaymentProposalRejected.EVENT_TYPE,
            PaymentProposalStatus.EXPIRED to PaymentProposalExpired.EVENT_TYPE,
            PaymentProposalStatus.EXECUTED to PaymentProposalExecuted.EVENT_TYPE,
            PaymentProposalStatus.EXECUTION_FAILED to PaymentProposalExecutionFailed.EVENT_TYPE,
        )

        assertThat(PaymentProposalEvents.EVENT_TYPES).containsExactlyInAnyOrderElementsOf(expectedTypes.values)
        expectedTypes.forEach { (status, eventType) ->
            val event = eventFor(status)
            val wire = mapper.readTree(mapper.writeValueAsString(event))

            assertThat(event.aggregateId).isEqualTo(proposalId)
            assertThat(event.aggregateType).isEqualTo(PaymentProposalEvents.AGGREGATE_TYPE)
            assertThat(event.eventType).isEqualTo(eventType)
            assertThat(event.version).isEqualTo(1)
            assertThat(event.occurredAt).isEqualTo(occurredAt)
            assertThat(wire["partyId"].asText()).isEqualTo(partyId.toString())
            assertThat(wire["grantId"].asText()).isEqualTo(grantId.toString())
            assertThat(wire["mcpClientId"].asText()).isEqualTo("connected-banking-client")
            assertThat(wire["status"].asText()).isEqualTo(status.name)
            assertThat(wire["revision"].asLong()).isEqualTo(7)
            assertThat(wire["operationType"].asText()).isEqualTo("DOMESTIC_PAYMENT")
            assertThat(wire["amount"].asText()).isEqualTo("125.50")
            assertThat(wire["currency"].asText()).isEqualTo("CZK")
            assertThat(wire["payloadSha256"].asText()).isEqualTo(payloadSha256)
            assertThat(wire["expiresAt"].asText()).isEqualTo("2026-11-29T09:05:00Z")
            assertThat(wire["executedPaymentId"].asText()).isEqualTo(paymentId.toString())
        }
    }

    @Test
    fun `aggregate factory preserves canonical instruction and terminal payment lineage`() {
        val proposal = PaymentProposal(
            id = proposalId,
            partyId = partyId,
            grantId = grantId,
            mcpClientId = "connected-banking-client",
            payload = payload,
            payloadSha256 = payloadSha256,
            status = PaymentProposalStatus.EXECUTED,
            createdAt = expiresAt.minusMinutes(10),
            expiresAt = expiresAt,
            revision = 7,
            executedPaymentId = paymentId,
        )

        val actual = PaymentProposalEvents.of(proposal, occurredAt)
        val expected = eventFor(PaymentProposalStatus.EXECUTED)

        assertThat(actual).isEqualTo(expected)
        assertThat(mapper.readTree(mapper.writeValueAsString(actual)).has("creditorIban")).isFalse()
        assertThat(mapper.readTree(mapper.writeValueAsString(actual)).has("reference")).isFalse()
    }
}
