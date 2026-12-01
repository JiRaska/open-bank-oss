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

class PaymentProposalLifecycleEvidenceTest {
    private val now = OffsetDateTime.of(2026, 11, 29, 11, 0, 0, 0, ZoneOffset.UTC)
    private val paymentId = UUID.fromString("00000000-0000-0000-0000-000000000611")

    @Test
    fun `only a pending proposal expires and approval survives the expiry boundary`() {
        val pending = proposal()
        val approved = pending.approve(PaymentProposalTest.VECTOR_SHA256, now)

        assertThat(pending.effectiveStatus(pending.expiresAt.minusNanos(1)))
            .isEqualTo(PaymentProposalStatus.PENDING)
        assertThat(pending.isOpen(pending.expiresAt.minusNanos(1))).isTrue()
        assertThat(pending.effectiveStatus(pending.expiresAt)).isEqualTo(PaymentProposalStatus.EXPIRED)
        assertThat(pending.isOpen(pending.expiresAt)).isFalse()
        assertThat(approved.effectiveStatus(approved.expiresAt)).isEqualTo(PaymentProposalStatus.APPROVED)
        assertThat(approved.isOpen(approved.expiresAt)).isFalse()
        assertThat(PaymentProposalStatus.PENDING.isTerminal).isFalse()
        assertThat(PaymentProposalStatus.APPROVED.isTerminal).isFalse()
        assertThat(PaymentProposalStatus.EXECUTION_FAILED.isTerminal).isTrue()
    }

    @Test
    fun `rejection and due expiration are distinct irreversible transitions`() {
        val rejected = proposal().reject(now)
        val due = proposal()
        val expired = due.expire(due.expiresAt)

        assertThat(rejected.status).isEqualTo(PaymentProposalStatus.REJECTED)
        assertThat(rejected.revision).isEqualTo(1)
        assertThat(rejected.decidedAt).isEqualTo(now)
        assertThatThrownBy { proposal().expire(now) }
            .isInstanceOf(PaymentProposalStateException::class.java)
            .hasMessageContaining("not due to expire")
        assertThat(expired.status).isEqualTo(PaymentProposalStatus.EXPIRED)
        assertThat(expired.revision).isEqualTo(1)
        assertThat(expired.decidedAt).isEqualTo(due.expiresAt)
        assertThatThrownBy { expired.expire(expired.expiresAt.plusSeconds(1)) }
            .isInstanceOf(PaymentProposalStateException::class.java)
    }

    @Test
    fun `execution failure requires the approved proposal and retains its first decision time`() {
        val pending = proposal()
        assertThatThrownBy { pending.recordExecutionFailed(PaymentProposalTest.VECTOR_SHA256, now) }
            .isInstanceOf(PaymentProposalStateException::class.java)

        val approved = pending.approve(PaymentProposalTest.VECTOR_SHA256, now)
        assertThatThrownBy { approved.recordExecutionFailed("f".repeat(64), now.plusSeconds(5)) }
            .isInstanceOf(PaymentProposalHashMismatchException::class.java)
        val failed = approved.recordExecutionFailed(PaymentProposalTest.VECTOR_SHA256, now.plusSeconds(5))

        assertThat(failed.status).isEqualTo(PaymentProposalStatus.EXECUTION_FAILED)
        assertThat(failed.revision).isEqualTo(2)
        assertThat(failed.decidedAt).isEqualTo(now)
        assertThat(failed.executedPaymentId).isNull()
        assertThatThrownBy { failed.recordExecutionFailed(PaymentProposalTest.VECTOR_SHA256, now.plusSeconds(6)) }
            .isInstanceOf(PaymentProposalStateException::class.java)
    }

    @Test
    fun `retry is refused when an approved proposal already has a payment identity`() {
        val approved = proposal().approve(PaymentProposalTest.VECTOR_SHA256, now)
        val alreadySubmitted = approved.copy(executedPaymentId = paymentId)

        assertThatThrownBy { alreadySubmitted.confirmRetry(PaymentProposalTest.VECTOR_SHA256, now.plusSeconds(1)) }
            .isInstanceOf(PaymentProposalStateException::class.java)
            .hasMessageContaining("can no longer be retried")
        assertThatThrownBy { proposal().confirmRetry(PaymentProposalTest.VECTOR_SHA256, now) }
            .isInstanceOf(PaymentProposalStateException::class.java)
            .hasMessageContaining("not APPROVED")
    }

    @Test
    fun `hash comparison accepts hexadecimal case without accepting another payload`() {
        val approved = proposal().approve(PaymentProposalTest.VECTOR_SHA256.uppercase(), now)

        assertThat(approved.status).isEqualTo(PaymentProposalStatus.APPROVED)
        assertThat(approved.payloadSha256).isEqualTo(PaymentProposalTest.VECTOR_SHA256)
    }

    @Test
    fun `payload limits are inclusive where safe and refuse extra precision`() {
        val atCeiling = PaymentProposalTest.vectorPayload(amount = "1000000")
        val referenceAtLimit = PaymentProposalTest.vectorPayload(reference = "x".repeat(140))

        assertThat(atCeiling.canonicalAmount).isEqualTo("1000000.00")
        assertThat(referenceAtLimit.reference).hasSize(140)
        assertThatThrownBy { PaymentProposalTest.vectorPayload(amount = "1000000.01") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("ceiling")
        assertThatThrownBy { PaymentProposalTest.vectorPayload(amount = "0.001") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("two fractional digits")
        assertThatThrownBy { PaymentProposalTest.vectorPayload(amount = "0") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("positive")
        assertThatThrownBy { PaymentProposalTest.vectorPayload(reference = "x".repeat(141)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("1..140")
        assertThatThrownBy { PaymentProposalTest.vectorPayload(reference = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `deduplication discriminates every field of the signed instruction`() {
        val original = PaymentProposalTest.vectorPayload()
        val sepa = original.copy(
            operationType = PaymentProposalOperationType.SEPA_PAYMENT,
            currency = "EUR",
        )
        val variants = listOf(
            sepa,
            original.copy(debtorAccountId = UUID.fromString("00000000-0000-0000-0000-000000000612")),
            original.copy(creditorIban = "CZ6508000000192000145407"),
            original.copy(creditorName = "Jiný příjemce"),
            original.copy(amount = BigDecimal("1250.51")),
            original.copy(reference = null),
            original.copy(reference = "Jiná reference"),
        )

        assertThat(original.sameInstructionAs(original.copy(amount = BigDecimal("1250.5")))).isTrue()
        assertThat(variants).allSatisfy { variant ->
            assertThat(original.sameInstructionAs(variant)).isFalse()
        }
    }

    private fun proposal() = PaymentProposal(
        id = PaymentProposalTest.VECTOR_ID,
        partyId = PaymentProposalTest.VECTOR_PARTY,
        grantId = UUID.fromString("00000000-0000-0000-0000-000000000613"),
        mcpClientId = "mcp-hosted-reference",
        payload = PaymentProposalTest.vectorPayload(),
        payloadSha256 = PaymentProposalTest.VECTOR_SHA256,
        status = PaymentProposalStatus.PENDING,
        createdAt = now,
        expiresAt = now.plusHours(24),
    )
}
