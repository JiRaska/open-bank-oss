// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.application.port.`in`.PaymentLimitReservationKey
import com.openbank.account.application.port.`in`.ReservePaymentLimitCommand
import com.openbank.account.domain.model.PaymentLimitRefusal
import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.account.domain.model.PaymentLimitReservationState
import com.openbank.account.domain.model.PaymentLimits
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import java.time.Instant

sealed interface PaymentLimitReserveOutcome {
    data class Created(val reservation: PaymentLimitReservation) : PaymentLimitReserveOutcome

    /** The payment id is known. Whether it is the same payment is for the caller to compare. */
    data class Existing(val reservation: PaymentLimitReservation) : PaymentLimitReserveOutcome

    data class Refused(val refusal: PaymentLimitRefusal) : PaymentLimitReserveOutcome

    data object AccountNotFound : PaymentLimitReserveOutcome
}

interface PaymentLimitReservationRepository {
    /**
     * Locks the account before choosing the reservation day and reading its usage. Calls [decide] and inserts
     * in one transaction that holds a write lock on the account row. Two reservations on one account
     * can therefore never both fit into headroom that only one of them has.
     */
    suspend fun reserve(
        command: ReservePaymentLimitCommand,
        decide: (accountCurrency: CurrencyCode, usedToday: Money) -> PaymentLimitRefusal?,
    ): PaymentLimitReserveOutcome

    suspend fun find(key: PaymentLimitReservationKey): PaymentLimitReservation?

    /** Moves a RESERVED row to [target]. False when no row was RESERVED any more. */
    suspend fun settle(
        key: PaymentLimitReservationKey,
        target: PaymentLimitReservationState,
        settledAt: Instant,
    ): Boolean
}

/** The bank's default limits. Null when none are set for the currency. */
interface PaymentLimitDefaults {
    fun forCurrency(currency: CurrencyCode): PaymentLimits?
}

enum class PaymentLimitResult {
    RESERVED,
    REPLAYED,
    REFUSED_PER_PAYMENT,
    REFUSED_PER_DAY,
    REFUSED_CURRENCY_MISMATCH,
    REFUSED_NOT_CONFIGURED,
    CONFLICT,
    CONFIRMED,
    RELEASED,
}

interface PaymentLimitMetrics {
    fun record(result: PaymentLimitResult)
}
