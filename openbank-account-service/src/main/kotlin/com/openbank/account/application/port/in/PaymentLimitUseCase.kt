// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

@file:Suppress("ktlint:standard:package-name")

package com.openbank.account.application.port.`in`

import com.openbank.account.domain.model.PaymentLimitReservation
import com.openbank.libs.domain.money.Money
import java.util.UUID

/** [rail] is the caller's verified identity, never a value from the request. */
data class ReservePaymentLimitCommand(val accountId: UUID, val paymentId: UUID, val amount: Money, val rail: String) {
    fun matches(stored: PaymentLimitReservation): Boolean = paymentId == stored.paymentId &&
        accountId == stored.accountId &&
        amount == stored.amount &&
        rail == stored.reservedBy
}

/** Which reservation to settle. One made by another rail is not found. */
data class PaymentLimitReservationKey(val accountId: UUID, val paymentId: UUID, val rail: String)

/** [replayed] is true when the payment already held this reservation. */
data class ReservedPaymentLimit(val reservation: PaymentLimitReservation, val replayed: Boolean)

interface PaymentLimitUseCase {
    suspend fun reserve(command: ReservePaymentLimitCommand): ReservedPaymentLimit

    /** The payment was accepted: the amount stays used. */
    suspend fun confirm(key: PaymentLimitReservationKey): PaymentLimitReservation

    /** The payment definitely did not happen: the amount is given back. */
    suspend fun release(key: PaymentLimitReservationKey): PaymentLimitReservation
}
