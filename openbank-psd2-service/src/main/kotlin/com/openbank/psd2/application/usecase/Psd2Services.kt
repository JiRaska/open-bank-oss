// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.libs.domain.account.CzechPaymentSymbol
import com.openbank.psd2.domain.model.DomesticCzPayment
import com.openbank.psd2.domain.model.SipoPayment

class ConsentNotFoundException(id: String) : RuntimeException("Consent not found: $id")
class ConsentUnauthorizedException(msg: String) : RuntimeException(msg)
class ConsentExpiredException : RuntimeException("The consent has expired")
class AccessExceededException(limit: Int) : RuntimeException("More than $limit accesses of this kind in 24 hours")

/** The TPP reused its request id for a different payment. */
class PaymentRequestReusedException :
    RuntimeException("The request identifier was already used for a different payment")
class PaymentNotFoundException(id: String) : RuntimeException("Payment not found: $id")
class TppNotAuthorizedException(tppId: String) : RuntimeException("TPP not authorized: $tppId")
class InvalidPaymentProductException(msg: String) : RuntimeException(msg)

// Replaces bare IllegalArgumentException (issue #526): a service-local
// ExceptionMapper<IllegalArgumentException> collided non-deterministically with
// openbank-libs-runtime's own mapper for the identical JDK type — both happen to answer 400,
// but the response BODY shapes differ (this service's Berlin Group NextGenPSD2 `tppMessages`
// array vs libs' generic ApiError envelope), so a TPP client could non-deterministically get
// either shape depending on which provider JAX-RS happened to pick.
class Psd2RequestFormatException(msg: String, cause: Throwable? = null) : RuntimeException(msg, cause)

/**
 * VS/SS are 1-10 ASCII digits and KS 1-4 (libs-domain [CzechPaymentSymbol]; KS matches the
 * domestic-payment column). Validated and normalised ONCE, and the normalised copy is what the
 * rest of initiation uses, so the value that passed the check is the value that is forwarded.
 * Blank is "no symbol": TPPs send "" for an unused field, and that was accepted before this check
 * existed. Runs before consent, like the CZK rule, so a malformed symbol is a 400.
 */
internal fun withNormalisedPaymentSymbols(payment: Any): Any = try {
    when (payment) {
        is DomesticCzPayment -> payment.copy(
            variableSymbol = CzechPaymentSymbol.VARIABLE.normalise(payment.variableSymbol),
            specificSymbol = CzechPaymentSymbol.SPECIFIC.normalise(payment.specificSymbol),
            constantSymbol = CzechPaymentSymbol.CONSTANT.normalise(payment.constantSymbol),
        )
        is SipoPayment -> payment.copy(variableSymbol = CzechPaymentSymbol.VARIABLE.normalise(payment.variableSymbol))
        else -> payment
    }
} catch (e: IllegalArgumentException) {
    throw Psd2RequestFormatException(e.message ?: "invalid payment symbol", e)
}
