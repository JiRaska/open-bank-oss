// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.psd2.application.port.`in`.ConfirmFundsQuery
import com.openbank.psd2.application.port.`in`.FundsConfirmationUseCase
import com.openbank.psd2.application.usecase.Psd2RequestFormatException
import com.openbank.psd2.domain.model.ObAccountRef
import com.openbank.psd2.domain.model.ObAmount
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

data class FundsConfirmationRequest(val account: ObAccountRef?, val instructedAmount: ObAmount?)

/**
 * Confirmation of funds for card issuers (PSD2 Art. 65, Berlin Group). `EidasMtlsFilter` admits only a TPP
 * with the role PIISP here.
 */
@Path("/v1/funds-confirmations")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class BerlinFundsResource(private val funds: FundsConfirmationUseCase) {
    @POST
    @Authorize(action = "psd2.read", resource = "")
    suspend fun confirm(
        request: FundsConfirmationRequest?,
        @HeaderParam("Consent-ID") consentId: String?,
        @HeaderParam("X-Request-ID") xRequestId: String?,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val requestId = fundsRequestId(xRequestId)
        if (consentId.isNullOrBlank()) {
            return Response.status(Response.Status.UNAUTHORIZED)
                .entity(BerlinXs2aMappers.tppError("CONSENT_INVALID", "Consent-ID header is mandatory")).build()
        }
        val amount = request?.instructedAmount ?: throw Psd2RequestFormatException("instructedAmount is mandatory")
        val query = ConfirmFundsQuery(consentId, fundsTpp(ctx), fundsIban(request.account), amount)
        val available = funds.fundsAvailable(query)
        return Response.ok(mapOf("fundsAvailable" to available)).header("X-Request-ID", requestId).build()
    }
}

/** Set by the filter from the verified certificate; without it the filter has already answered. */
internal fun fundsTpp(ctx: ContainerRequestContext): String =
    checkNotNull(ctx.getProperty("tppId") as? String) { "no TPP identity on a gated path" }

internal fun fundsRequestId(value: String?): String =
    value?.ifBlank { null } ?: throw Psd2RequestFormatException("X-Request-ID header is mandatory")

internal fun fundsIban(account: ObAccountRef?): String =
    account?.iban?.ifBlank { null } ?: throw Psd2RequestFormatException("account.iban is mandatory")
