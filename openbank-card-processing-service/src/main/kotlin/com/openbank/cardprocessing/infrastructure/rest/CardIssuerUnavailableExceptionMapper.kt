// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.infrastructure.rest

import com.openbank.cardprocessing.application.port.out.CardIssuerUnavailableException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider

/**
 * An authorisation cannot be recorded when the card lookup never completed: the row needs the
 * account card-issuance would have named. The honest fail-closed answer is 503, the same one token
 * provisioning already gives. A decision call that fails after the card is known still declines
 * with `ISSUER_UNAVAILABLE`, because that decision can be recorded.
 *
 * libs-runtime cannot map this service-local exception. Without this mapper it becomes 500.
 */
@Provider
class CardIssuerUnavailableExceptionMapper : ExceptionMapper<CardIssuerUnavailableException> {
    override fun toResponse(exception: CardIssuerUnavailableException): Response =
        Response.status(Response.Status.SERVICE_UNAVAILABLE)
            .entity(
                mapOf(
                    "reason" to "ISSUER_UNAVAILABLE",
                    "message" to "card-issuance could not be reached",
                ),
            )
            .build()
}
