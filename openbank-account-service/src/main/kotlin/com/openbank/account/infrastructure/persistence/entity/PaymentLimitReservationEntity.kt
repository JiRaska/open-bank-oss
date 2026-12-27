// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.entity

import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.account.domain.model.PaymentLimitReservationState
import com.openbank.libs.domain.money.Money
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "account_payment_limit_reservations")
class PaymentLimitReservationEntity {

    @Id
    @Column(name = "payment_id", nullable = false, updatable = false)
    lateinit var paymentId: UUID

    @Column(name = "account_id", nullable = false, updatable = false)
    lateinit var accountId: UUID

    @Column(name = "amount", nullable = false, updatable = false, precision = 20, scale = 6)
    lateinit var amount: BigDecimal

    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    lateinit var currency: String

    @Column(name = "reserved_by", nullable = false, updatable = false, length = 255)
    lateinit var reservedBy: String

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 20)
    lateinit var state: PaymentLimitReservationState

    @Column(name = "reserved_at", nullable = false, updatable = false)
    lateinit var reservedAt: Instant

    @Column(name = "settled_at")
    var settledAt: Instant? = null

    fun toDomain(): PaymentLimitReservation = PaymentLimitReservation(
        paymentId = paymentId,
        accountId = accountId,
        amount = Money.of(amount, currency),
        reservedBy = reservedBy,
        state = state,
        reservedAt = reservedAt,
        settledAt = settledAt,
    )

    companion object {
        fun fromDomain(reservation: PaymentLimitReservation) = PaymentLimitReservationEntity().apply {
            paymentId = reservation.paymentId
            accountId = reservation.accountId
            amount = reservation.amount.amount
            reservedBy = reservation.reservedBy
            currency = reservation.amount.currency.code
            state = reservation.state
            reservedAt = reservation.reservedAt
            settledAt = reservation.settledAt
        }
    }
}
