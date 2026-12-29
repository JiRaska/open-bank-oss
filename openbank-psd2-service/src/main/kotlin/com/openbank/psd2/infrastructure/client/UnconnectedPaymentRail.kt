// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.openbank.psd2.application.port.out.TransactionServiceClient
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.PaymentStatus
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal

/**
 * Payment initiation is not connected to a payment rail yet (#15016). It refuses, because the
 * alternative is telling a TPP that money moved when nothing did.
 */
@ApplicationScoped
class UnconnectedPaymentRail : TransactionServiceClient {

    override suspend fun initiatePayment(
        debtorIban: String,
        creditorIban: String,
        creditorName: String,
        amount: BigDecimal,
        currency: String,
        endToEndId: String?,
        remittanceInfo: String?,
        idempotencyKey: String,
    ): String = throw UpstreamUnavailableException(RAIL)

    override suspend fun getPaymentStatus(paymentId: String): PaymentStatus = throw UpstreamUnavailableException(RAIL)

    private companion object {
        const val RAIL = "payment rail"
    }
}
