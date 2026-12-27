// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.Authorize
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.psd2.application.port.`in`.AuthorisationQuery
import com.openbank.psd2.application.port.`in`.ConsentKind
import com.openbank.psd2.application.port.`in`.ConsentManagementUseCase
import com.openbank.psd2.application.port.`in`.CreateFundsConsentCommand
import com.openbank.psd2.application.port.`in`.DeleteConsentCommand
import com.openbank.psd2.application.port.`in`.GetConsentQuery
import com.openbank.psd2.domain.model.ObAccountRef
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

data class FundsConsentRequest(val account: ObAccountRef?)

/**
 * The consent behind [BerlinFundsResource], for the role PIISP only. It is its own kind: it opens no
 * account data, and an account information consent does not open a confirmation of funds.
 */
@Path("/v2/consents/confirmation-of-funds")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class BerlinFundsConsentResource(
    private val consents: ConsentManagementUseCase,
    private val idempotencyStore: IdempotencyStore,
    private val objectMapper: ObjectMapper,
) {
    @POST
    @Authorize(action = "psd2.create", resource = "")
    suspend fun createConsent(
        request: FundsConsentRequest?,
        @HeaderParam("X-Request-ID") xRequestId: String?,
        @HeaderParam("TPP-Redirect-URI") redirectUri: String?,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val requestId = fundsRequestId(xRequestId)
        val tppId = fundsTpp(ctx)
        val iban = fundsIban(request?.account)
        return Psd2Idempotency.execute(
            idempotencyStore,
            "psd2:v2:funds-consent:$tppId:$requestId",
            RequestFingerprints.of(
                objectMapper,
                "POST",
                "/v2/consents/confirmation-of-funds",
                mapOf("iban" to iban, "redirectUri" to redirectUri),
            ),
            replay = { cached -> Response.status(cached.statusCode).header("X-Request-ID", requestId) },
            conflict = { code, text -> Psd2Idempotency.conflictResponse(code, text).header("X-Request-ID", requestId) },
        ) {
            val tppName = ctx.getProperty("tppName") as? String ?: tppId
            val consent = consents.createFundsConsent(
                CreateFundsConsentCommand(tppId, tppName, iban, redirectUri, requestId),
            )
            val body = mapOf(
                "consentStatus" to BerlinXs2aMappers.consentStatus(consent.consentStatus),
                "consentId" to consent.consentId,
                "_links" to with(consent.links) {
                    listOf("self" to self, "status" to status, "scaStatus" to scaStatus)
                        .filter { it.second != null }.associate { (name, path) -> name to mapOf("href" to path) }
                },
            )
            Psd2Idempotency.Completed(
                Response.status(Response.Status.CREATED)
                    .header("X-Request-ID", requestId)
                    .header("Location", consent.links.self)
                    .header("ASPSP-SCA-Approach", "DECOUPLED")
                    .entity(body)
                    .build(),
                Response.Status.CREATED.statusCode,
                objectMapper.writeValueAsString(body),
            )
        }
    }

    @GET
    @Path("/{consentId}/status")
    @Authorize(action = "psd2.read", resource = "#consentId")
    suspend fun consentStatus(
        @PathParam("consentId") consentId: String,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val status = consents.getConsentStatus(GetConsentQuery(consentId, fundsTpp(ctx), FUNDS))
        return Response.ok(mapOf("consentStatus" to BerlinXs2aMappers.consentStatus(status))).build()
    }

    @GET
    @Path("/{consentId}/authorisations/{authorisationId}")
    @Authorize(action = "psd2.read", resource = "#consentId")
    suspend fun authorisation(
        @PathParam("consentId") consentId: String,
        @PathParam("authorisationId") authorisationId: String,
        @Context ctx: ContainerRequestContext,
    ): Response {
        val found = consents.getAuthorisation(AuthorisationQuery(consentId, authorisationId, fundsTpp(ctx), FUNDS))
        return Response.ok(mapOf("scaStatus" to found.scaStatus.wire)).build()
    }

    @DELETE
    @Path("/{consentId}")
    @Authorize(action = "psd2.delete", resource = "#consentId")
    suspend fun deleteConsent(
        @PathParam("consentId") consentId: String,
        @Context ctx: ContainerRequestContext,
    ): Response {
        consents.deleteConsent(DeleteConsentCommand(consentId, fundsTpp(ctx), FUNDS))
        return Response.noContent().build()
    }
}

private val FUNDS = ConsentKind.FUNDS_CONFIRMATION
