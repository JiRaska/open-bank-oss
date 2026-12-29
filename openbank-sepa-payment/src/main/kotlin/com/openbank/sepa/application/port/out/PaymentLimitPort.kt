// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.out

import com.openbank.sepa.domain.model.SepaPayment
import io.smallrye.mutiny.Uni

enum class PaymentLimitAnswer { BYPASSED, RESERVED, REFUSED, UNAVAILABLE }

enum class PaymentLimitSettlement { CONFIRM, RELEASE }

/** A reservation is keyed by the payment ID across all retries. Only a proven refusal frees the amount. */
interface PaymentLimitPort {
    val enabled: Boolean

    fun reserve(payment: SepaPayment): Uni<PaymentLimitAnswer>

    fun settle(payment: SepaPayment, settlement: PaymentLimitSettlement): Uni<Void>

    object Disabled : PaymentLimitPort {
        override val enabled: Boolean = false

        override fun reserve(payment: SepaPayment): Uni<PaymentLimitAnswer> =
            Uni.createFrom().item(PaymentLimitAnswer.BYPASSED)

        override fun settle(payment: SepaPayment, settlement: PaymentLimitSettlement): Uni<Void> =
            Uni.createFrom().voidItem()
    }
}
