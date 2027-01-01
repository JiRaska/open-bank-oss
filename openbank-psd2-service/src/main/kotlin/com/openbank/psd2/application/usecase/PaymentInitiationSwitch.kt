// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import com.openbank.psd2.domain.model.PaymentProduct
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/** Payment initiation is switched off in this deployment; account information and consents are not affected. */
class PaymentInitiationUnavailableException : RuntimeException("Payment initiation is not available")

/**
 * Whether third parties may initiate payments here (#15016). Only the value `true` switches it on. While it
 * is off no payment is recorded, no payer is asked and nothing is sent to a payment service; a payment that
 * was sent earlier can still be looked up. The SEPA products need their own `true` as well: the SEPA payment
 * services cannot route a payment without the creditor bank's BIC, which is not derived from the IBAN yet.
 */
@ApplicationScoped
class PaymentInitiationSwitch(
    @ConfigProperty(name = "openbank.psd2.payment-initiation.enabled", defaultValue = "false")
    private val configured: String,
    @ConfigProperty(name = "openbank.psd2.payment-initiation.sepa-enabled", defaultValue = "false")
    private val sepaConfigured: String,
) {
    fun isOn(product: PaymentProduct): Boolean = when (product) {
        PaymentProduct.SEPA_CREDIT_TRANSFERS, PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS ->
            configured == "true" && sepaConfigured == "true"
        // SIPO has no payment service and is refused by its own answer.
        PaymentProduct.DOMESTIC_CZ, PaymentProduct.SIPO -> configured == "true"
    }

    fun requireOn(product: PaymentProduct) {
        if (!isOn(product)) throw PaymentInitiationUnavailableException()
    }
}
