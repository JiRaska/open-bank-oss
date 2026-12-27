// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.application.port.out

import com.openbank.sepainstant.domain.model.SctInstPayment
import io.smallrye.mutiny.Uni

enum class PaymentLimitAnswer { BYPASSED, RESERVED, REFUSED, UNAVAILABLE }

enum class PaymentLimitSettlement { CONFIRM, RELEASE }

/** A reservation is keyed by the payment ID across all retries. Only a proven refusal frees the amount. */
interface PaymentLimitPort {
    fun reserve(payment: SctInstPayment): Uni<PaymentLimitAnswer>

    fun settle(payment: SctInstPayment, settlement: PaymentLimitSettlement): Uni<Void>

    object Disabled : PaymentLimitPort {
        override fun reserve(payment: SctInstPayment): Uni<PaymentLimitAnswer> =
            Uni.createFrom().item(PaymentLimitAnswer.BYPASSED)

        override fun settle(payment: SctInstPayment, settlement: PaymentLimitSettlement): Uni<Void> =
            Uni.createFrom().voidItem()
    }
}
