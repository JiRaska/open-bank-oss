// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.PaymentLimitRefusedException
import com.openbank.account.domain.model.PaymentLimitRefusal
import com.openbank.libs.api.error.ApiError
import com.openbank.libs.domain.identifiers.Ids
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import java.time.Instant

private const val UNPROCESSABLE = 422
private const val UNAVAILABLE = 503

/**
 * A payment over a limit is 422: the request is valid and the answer is no. A currency without
 * limits is 503: the bank's configuration is missing, so no decision was made. Neither body names
 * an amount.
 */
@Provider
class PaymentLimitExceptionMapper : ExceptionMapper<PaymentLimitRefusedException> {
    override fun toResponse(exception: PaymentLimitRefusedException): Response {
        val (status, code, message) = when (exception.refusal) {
            PaymentLimitRefusal.PER_PAYMENT ->
                Triple(UNPROCESSABLE, "PAYMENT_LIMIT_PER_PAYMENT", "The payment is over the per-payment limit")
            PaymentLimitRefusal.PER_DAY ->
                Triple(UNPROCESSABLE, "PAYMENT_LIMIT_PER_DAY", "The payment is over the daily limit")
            PaymentLimitRefusal.CURRENCY_MISMATCH ->
                Triple(UNPROCESSABLE, "PAYMENT_LIMIT_CURRENCY", "The payment is not in the account's currency")
            PaymentLimitRefusal.NOT_CONFIGURED ->
                Triple(UNAVAILABLE, "PAYMENT_LIMIT_NOT_CONFIGURED", "No payment limits are set for this currency")
        }
        return Response.status(status)
            .entity(ApiError(Ids.randomId().toString(), status, code, message, timestamp = Instant.now()))
            .build()
    }
}
