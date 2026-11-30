// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class PaymentProposalInstructionEvidenceTest {
    private val source = UUID.fromString("00000000-0000-0000-0000-000000000801")
    private val destination = UUID.fromString("00000000-0000-0000-0000-000000000802")
    private val payload = OwnAccountTransferProposalPayload(source, destination, BigDecimal("250"), "CZK")

    @Test
    fun `own-account instruction compares every signed field and canonicalises decimal scale`() {
        val variants = listOf(
            payload.copy(debtorAccountId = destination, destinationAccountId = source),
            payload.copy(destinationAccountId = UUID.fromString("00000000-0000-0000-0000-000000000803")),
            payload.copy(amount = BigDecimal("250.01")),
            payload.copy(currency = "EUR"),
        )

        assertThat(payload.canonicalAmount).isEqualTo("250.00")
        assertThat(payload.copy(amount = PaymentProposalPayload.MAX_AMOUNT).canonicalAmount).isEqualTo("1000000.00")
        assertThat(payload.sameInstructionAs(payload.copy(amount = BigDecimal("250.00")))).isTrue()
        variants.forEach { assertThat(payload.sameInstructionAs(it)).isFalse() }
        assertThat(payload.sameInstructionAs(PaymentProposalTest.vectorPayload())).isFalse()
        assertThatThrownBy { payload.copy(amount = BigDecimal("0.001")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `proposal approval identity and payload text limits have exact stable values`() {
        val id = UUID.fromString("00000000-0000-0000-0000-000000000804")
        val nameAtLimit = PaymentProposalTest.vectorPayload().copy(creditorName = "n".repeat(70))

        assertThat(PaymentProposal.approvalRequestId(id)).isEqualTo("mcp-proposal:$id")
        assertThat(nameAtLimit.creditorName).hasSize(70)
        assertThatThrownBy { PaymentProposalTest.vectorPayload().copy(creditorName = "n".repeat(71)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("1..70")
    }

    @Test
    fun `recertification audiences retain their exact review cadence`() {
        val from = OffsetDateTime.of(2026, 11, 30, 12, 0, 0, 0, ZoneOffset.UTC)
        val expected = linkedMapOf(
            DelegationRecertificationAudience.PERSONAL to 12L,
            DelegationRecertificationAudience.FOP to 12L,
            DelegationRecertificationAudience.SME to 6L,
            DelegationRecertificationAudience.CORPORATE to 3L,
        )

        expected.forEach { (audience, months) ->
            assertThat(audience.reviewMonths).isEqualTo(months)
            assertThat(audience.nextDueAt(from)).isEqualTo(from.plusMonths(months))
        }
    }
}
