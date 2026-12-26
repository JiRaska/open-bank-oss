// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.domain.money.Money
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.model.refundRequest
import com.openbank.transaction.domain.model.refundablePayment
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

class DisputeRefundTransactionTest {
    private val now = Instant.parse("2026-12-03T09:00:00Z")
    private val debited = LocalDate.of(2026, 12, 1)

    @Test
    fun `the refund is never valued after the day the account was debited`() {
        // A converted payment settles later, a future-dated one is valued later, a back-dated one earlier.
        val converted = refundablePayment().copy(
            amount = Money.of(BigDecimal("28.00"), "EUR"),
            fxRate = BigDecimal("25.00"),
            valueDate = debited.plusDays(2),
        )
        val futureDated = refundablePayment().copy(valueDate = debited.plusDays(10))
        val backDated = refundablePayment().copy(valueDate = debited.minusDays(1))

        listOf(converted, futureDated).forEach { payment ->
            assertThat(refundTransaction(refundRequest(payment), payment, now).valueDate).isEqualTo(debited)
        }
        assertThat(refundTransaction(refundRequest(backDated), backDated, now).valueDate)
            .isEqualTo(debited.minusDays(1))
    }

    @Test
    fun `the refund credits what left the account, in its currency, and names the payment`() {
        val payment = refundablePayment().copy(amount = Money.of(BigDecimal("28.00"), "EUR"))
        val refund = refundTransaction(refundRequest(payment), payment, now)
        assertThat(refund.amount).isEqualTo(payment.baseAmount)
        assertThat(refund.type).isEqualTo(TransactionType.REVERSAL)
        assertThat(refund.sourceAccountId).isNull()
        assertThat(refund.targetAccountId).isEqualTo(payment.sourceAccountId)
        assertThat(refund.reversalOf).isEqualTo(payment.id)
        assertThat(refund.bookingDate).isEqualTo("2026-12-03")
        assertThat(refund.isDisputeRefund()).isTrue()
        assertThat(payment.isDisputeRefund()).isFalse()
    }
}
