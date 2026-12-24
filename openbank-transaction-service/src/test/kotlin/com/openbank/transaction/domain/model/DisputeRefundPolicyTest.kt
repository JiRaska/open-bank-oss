// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.domain.model

import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class DisputeRefundPolicyTest {
    private val payment = refundablePayment()
    private val request = refundRequest(payment)

    @Test
    fun `the whole payment, or a part of it, may be refunded`() {
        assertThat(refusal(request)).isNull()
        assertThat(refusal(request.copy(amount = BigDecimal("700")))).isNull()
        assertThat(refusal(request.copy(fullRefund = false, amount = BigDecimal("0.01")))).isNull()
        assertThat(refusal(request, payment.copy(type = TransactionType.TRANSFER))).isNull()
    }

    @Test
    fun `an amount other than the one debited is refused`() {
        listOf("699.99", "700.01", "0", "-700.00").forEach {
            assertThat(refusal(request.copy(amount = BigDecimal(it)))).`as`("full $it")
                .isEqualTo(DisputeRefundRefusal.AMOUNT_MISMATCH)
        }
        listOf("700.00", "700.01", "0", "-1", "1.005").forEach {
            assertThat(refusal(request.copy(fullRefund = false, amount = BigDecimal(it)))).`as`("partial $it")
                .isEqualTo(DisputeRefundRefusal.AMOUNT_MISMATCH)
        }
    }

    @Test
    fun `a converted payment is refunded in what left the account`() {
        val converted = payment.copy(amount = Money.of(BigDecimal("28.00"), "EUR"))
        assertThat(refusal(request, converted)).isNull()
        assertThat(refusal(request.copy(amount = BigDecimal("28.00"), currencyCode = "EUR"), converted))
            .isEqualTo(DisputeRefundRefusal.CURRENCY_MISMATCH)
    }

    @Test
    fun `a refund two people did not decide is refused before anything else is said about the payment`() {
        listOf(
            request.copy(makerId = null),
            request.copy(checkerId = null),
            request.copy(checkerId = " "),
            request.copy(checkerId = request.makerId),
        ).forEach {
            assertThat(DisputeRefundPolicy.refusal(it, null, alreadyRefunded = false))
                .isEqualTo(DisputeRefundRefusal.FOUR_EYES_MISSING)
        }
    }

    @Test
    fun `only a completed customer payment from the disputed account is refunded`() {
        assertThat(DisputeRefundPolicy.refusal(request, null, alreadyRefunded = false))
            .isEqualTo(DisputeRefundRefusal.ORIGINAL_NOT_FOUND)
        assertThat(DisputeRefundPolicy.refusal(request, payment, alreadyRefunded = true))
            .isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
        assertThat(refusal(request, payment.copy(status = TransactionStatus.REVERSED)))
            .isEqualTo(DisputeRefundRefusal.ALREADY_REFUNDED)
        assertThat(refusal(request, payment.copy(status = TransactionStatus.PENDING)))
            .isEqualTo(DisputeRefundRefusal.ORIGINAL_NOT_COMPLETED)
        assertThat(refusal(request, payment.copy(type = TransactionType.CREDIT)))
            .isEqualTo(DisputeRefundRefusal.ORIGINAL_NOT_A_CUSTOMER_PAYMENT)
        assertThat(refusal(request, payment.copy(type = TransactionType.REVERSAL)))
            .isEqualTo(DisputeRefundRefusal.ORIGINAL_NOT_A_CUSTOMER_PAYMENT)
        assertThat(refusal(request.copy(accountId = UUID.randomUUID())))
            .isEqualTo(DisputeRefundRefusal.ACCOUNT_MISMATCH)
    }

    @Test
    fun `a redelivery is the same request whatever the scale of its amount`() {
        assertThat(request.sameFactsAs(request.copy(amount = BigDecimal("700.000000")))).isTrue()
        assertThat(request.sameFactsAs(request.copy(amount = BigDecimal("700.01")))).isFalse()
        assertThat(request.sameFactsAs(request.copy(checkerId = "someone else"))).isFalse()
    }

    private fun refusal(request: DisputeRefundRequest, original: Transaction = payment) =
        DisputeRefundPolicy.refusal(request, original, alreadyRefunded = false)
}

/** A completed payment of 700.00 CZK out of a customer's account. */
internal fun refundablePayment(): Transaction {
    val day = LocalDate.of(2026, 12, 1)
    val now = Instant.parse("2026-12-01T09:00:00Z")
    val id = UUID.randomUUID()
    return Transaction(
        id = id,
        referenceNumber = "TXN${id.toString().replace("-", "")}",
        type = TransactionType.DEBIT,
        sourceAccountId = UUID.randomUUID(),
        targetAccountId = null,
        amount = Money.of(BigDecimal("700.00"), "CZK"),
        fxRate = null,
        baseAmount = Money.of(BigDecimal("700.00"), "CZK"),
        status = TransactionStatus.COMPLETED,
        description = "Card-not-present payment",
        valueDate = day,
        bookingDate = day,
        initiatedAt = now,
        completedAt = now,
        failedAt = null,
        failureReason = null,
        idempotencyKey = "refundable-$id",
        version = 0L,
    )
}

internal fun refundRequest(payment: Transaction) = DisputeRefundRequest(
    disputeId = UUID.randomUUID(),
    originalTransactionId = payment.id,
    accountId = checkNotNull(payment.sourceAccountId),
    fullRefund = true,
    amount = payment.baseAmount.amount,
    currencyCode = payment.baseAmount.currency.code,
    dueDate = LocalDate.of(2026, 12, 3),
    makerId = "maker",
    checkerId = "checker",
)
