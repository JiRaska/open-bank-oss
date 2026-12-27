// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model

import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import java.time.Instant
import java.util.UUID

/** RESERVED and CONFIRMED both use up the daily limit; only RELEASED gives the amount back. */
enum class PaymentLimitReservationState {
    RESERVED,
    CONFIRMED,
    RELEASED,
}

/** The two amounts one account currency is held to. */
data class PaymentLimits(val perPayment: Money, val perDay: Money) {
    init {
        require(perPayment.currency == perDay.currency) { "both payment limits must be in one currency" }
        require(perPayment.isPositive() && perDay.isPositive()) { "payment limits must be positive" }
        require(perPayment <= perDay) { "the per-payment limit must not exceed the daily limit" }
    }
}

/**
 * Part of an account's daily limit held by one payment (ADR-0374 D5).
 *
 * [paymentId] is the key: one payment holds at most one reservation. [reservedAt] decides which day
 * the amount counts towards, whenever the payment is confirmed. [reservedBy] is the payment rail's own
 * identity: the row says who reserved, and only that rail can settle.
 */
data class PaymentLimitReservation(
    val paymentId: UUID,
    val accountId: UUID,
    val amount: Money,
    val reservedBy: String,
    val state: PaymentLimitReservationState = PaymentLimitReservationState.RESERVED,
    val reservedAt: Instant,
    val settledAt: Instant? = null,
) {
    init {
        require(amount.isPositive()) { "a reserved amount must be positive" }
        require(reservedBy.isNotBlank()) { "a reservation names the rail that made it" }
        require((state == PaymentLimitReservationState.RESERVED) == (settledAt == null)) {
            "settledAt is set exactly when the reservation has left RESERVED (is $state)"
        }
    }

    fun isSamePayment(other: PaymentLimitReservation): Boolean = paymentId == other.paymentId &&
        accountId == other.accountId &&
        amount == other.amount &&
        reservedBy == other.reservedBy
}

enum class PaymentLimitRefusal {
    PER_PAYMENT,
    PER_DAY,

    /** The payment is not in the account's currency. Nothing is converted. */
    CURRENCY_MISMATCH,

    /** The bank has set no limits for the account's currency, so there is nothing to decide against. */
    NOT_CONFIGURED,
}

object PaymentLimitPolicy {

    /** Start of the calendar day in the bank's own time zone that contains [now]. */
    fun dayStart(now: Instant): Instant = now.atZone(AccountingClock.BANK_ZONE)
        .toLocalDate()
        .atStartOfDay(AccountingClock.BANK_ZONE)
        .toInstant()

    /** Null means the payment fits. An amount equal to a limit fits. */
    fun refusal(
        accountCurrency: CurrencyCode,
        amount: Money,
        limits: PaymentLimits?,
        usedToday: Money,
    ): PaymentLimitRefusal? = when {
        amount.currency != accountCurrency -> PaymentLimitRefusal.CURRENCY_MISMATCH
        limits == null || limits.perDay.currency != accountCurrency -> PaymentLimitRefusal.NOT_CONFIGURED
        amount > limits.perPayment -> PaymentLimitRefusal.PER_PAYMENT
        usedToday + amount > limits.perDay -> PaymentLimitRefusal.PER_DAY
        else -> null
    }
}
