// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import com.openbank.domestic.domain.model.DomesticPayment

/** What account-service said about the payment's part of the debtor account's limits (ADR-0374 D5). */
enum class PaymentLimitAnswer {
    RESERVED,
    OVER_LIMIT,

    /** Limits exist only in the account's own currency, so a payment in another one has none. */
    OTHER_CURRENCY,

    /** No usable answer. It is neither permission to send nor a reason to refuse. */
    UNAVAILABLE,
}

/** How a reservation ended. [NONE] means there was nothing reserved for the payment. */
enum class PaymentLimitSettlement { DONE, NONE, FAILED }

interface PaymentLimitPort {
    /** The payment id is the key: asking again for the same payment returns the same reservation. */
    suspend fun reserve(payment: DomesticPayment): PaymentLimitAnswer

    suspend fun confirm(payment: DomesticPayment): PaymentLimitSettlement

    suspend fun release(payment: DomesticPayment): PaymentLimitSettlement
}

/** Counts answers and settlements. Carries no payment, account or amount. */
interface PaymentLimitMetricsPort {
    fun recordAnswer(answer: PaymentLimitAnswer)

    /** A reservation could not be confirmed or released, so it stays open in account-service. */
    fun recordSettlementFailed()
}
