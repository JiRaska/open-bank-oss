// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.contribution

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/**
 * Money bounds at the edge of S3: positive, at most two decimals, below the ceiling —
 * an out-of-bounds amount is refused here rather than stored and reconciled later. The
 * employer batch must reconcile to the payment to the penny, and an unmatched payment
 * leaves the operator queue only by an explicit, attributable decision.
 */
class ContributionModelsTest {

    private val now = Instant.parse("2026-11-01T10:00:00Z")

    private fun contribution(
        amount: String = "1000",
        source: ContributionSource = ContributionSource.PARTICIPANT,
        employer: UUID? = null,
        currency: String = "CZK",
        paymentId: String = "p-1",
    ) = Contribution(
        id = UUID.randomUUID(), contractId = UUID.randomUUID(), paymentId = paymentId,
        source = source, channel = ContributionChannel.BANK_TRANSFER,
        amount = BigDecimal(amount), currency = currency,
        valueDate = LocalDate.parse("2026-05-15"), employerPartyId = employer, receivedAt = now,
    )

    @Test
    fun `amount bounds refuse zero, negative, over-decimal and over-ceiling amounts`() {
        assertThatThrownBy { contribution("0") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution("-1") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution("1.001") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution("1000000000") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(contribution("999999999.99").amount).isEqualByComparingTo("999999999.99")
        // Trailing zeros do not count as decimals.
        assertThat(contribution("1.10").amount).isEqualByComparingTo("1.10")
    }

    @Test
    fun `currency and token bounds are enforced`() {
        assertThatThrownBy { contribution(currency = "czk") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution(currency = "CZK1") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution(paymentId = " ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution(paymentId = "x".repeat(PAYMENT_ID_MAX + 1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(contribution(paymentId = "x".repeat(PAYMENT_ID_MAX)).paymentId).hasSize(PAYMENT_ID_MAX)
    }

    @Test
    fun `an employer contribution and only that one names its employer`() {
        assertThatThrownBy { contribution(source = ContributionSource.EMPLOYER, employer = null) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { contribution(employer = UUID.randomUUID()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(contribution(source = ContributionSource.EMPLOYER, employer = UUID.randomUUID()).employerPartyId)
            .isNotNull
    }

    @Test
    fun `tax year and period derive from the value date`() {
        val c = contribution()
        assertThat(c.taxYear).isEqualTo(2026)
        assertThat(c.period).isEqualTo(YearMonth.of(2026, 5))
    }

    private fun payment(amount: String = "1000", reference: String? = "REF-1", paymentId: String = "p-1") =
        IncomingPayment(
            paymentId = paymentId,
            amount = BigDecimal(amount),
            currency = "CZK",
            valueDate = LocalDate.parse("2026-05-15"),
            reference = reference,
            channel = ContributionChannel.BANK_TRANSFER,
        )

    @Test
    fun `an incoming payment validates reference and payer account widths`() {
        assertThatThrownBy { payment(reference = "x".repeat(REFERENCE_MAX + 1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(payment(reference = "x".repeat(REFERENCE_MAX)).reference).hasSize(REFERENCE_MAX)
        assertThat(payment(reference = null).reference).isNull()
        assertThatThrownBy { payment("0") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            payment().copy(payerAccount = "x".repeat(REFERENCE_MAX + 1))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an unmatched payment is assigned or returned exactly once, with an actor`() {
        val unmatched = UnmatchedPayment(
            id = UUID.randomUUID(),
            payment = payment(),
            reason = UnmatchedReason.UNKNOWN_REFERENCE,
            status = UnmatchedStatus.OPEN,
            createdAt = now,
        )
        val contract = UUID.randomUUID()
        val assigned = unmatched.assign(contract, "operator-1", now.plusSeconds(60))
        assertThat(assigned.status).isEqualTo(UnmatchedStatus.ASSIGNED)
        assertThat(assigned.resolvedContractId).isEqualTo(contract)
        assertThat(assigned.resolvedBy).isEqualTo("operator-1")
        assertThatThrownBy { assigned.assign(UUID.randomUUID(), "operator-2", now) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { assigned.returnToPayer("operator-2", now) }
            .isInstanceOf(IllegalStateException::class.java)
        val returned = unmatched.returnToPayer("operator-1", now.plusSeconds(60))
        assertThat(returned.status).isEqualTo(UnmatchedStatus.RETURNED)
        assertThat(returned.resolvedContractId).isNull()
        assertThatThrownBy { returned.returnToPayer("operator-2", now) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    private fun batch(paymentAmount: String, vararg lines: String) = EmployerBatch(
        employerPartyId = UUID.randomUUID(),
        payment = payment(paymentAmount),
        lines = lines.map { EmployerBatchLine("REF-$it", BigDecimal(it)) },
    )

    @Test
    fun `an employer batch must reconcile to the payment`() {
        val batch = batch("1000", "600", "400")
        assertThat(batch.linePaymentId(1)).isEqualTo("p-1#1")
        assertThat(batch.linePaymentId(2)).isEqualTo("p-1#2")
        assertThatThrownBy { batch("1000", "600", "401") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("1001") // the refused sum is named, not coerced to a scale
        assertThatThrownBy { batch("1000") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("at least one line")
    }

    @Test
    fun `batch line ids leave room for the suffix and lines are bounded`() {
        val longId = "x".repeat(PAYMENT_ID_MAX - 5)
        assertThatThrownBy {
            EmployerBatch(
                UUID.randomUUID(),
                payment(paymentId = longId),
                listOf(EmployerBatchLine("R", BigDecimal.ONE)),
            )
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("too long")
        val atLimit = "x".repeat(PAYMENT_ID_MAX - 6)
        EmployerBatch(
            UUID.randomUUID(),
            payment(amount = "1", paymentId = atLimit),
            listOf(EmployerBatchLine("R", BigDecimal.ONE)),
        )
        assertThatThrownBy {
            batch("1000", *Array(EmployerBatch.MAX_LINES + 1) { "0.01" })
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { EmployerBatchLine(" ", BigDecimal.ONE) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { EmployerBatchLine("R", BigDecimal("0.001")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
