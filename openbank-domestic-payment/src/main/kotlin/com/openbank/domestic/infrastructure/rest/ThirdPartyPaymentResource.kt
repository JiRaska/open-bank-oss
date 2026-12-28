// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.domestic.application.usecase.ThirdPartyPaymentLookup
import com.openbank.domestic.domain.model.InitiatorScope
import com.openbank.libs.authz.Authorize
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/**
 * Finds a third-party payment by the initiation it was made for (#15016). An unknown one is a 200 that
 * says so: a 404 could also mean that this version has no such endpoint, and the caller refuses the
 * payment on the strength of the answer.
 */
@Path("/api/v1/domestic-payments/third-party")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Domestic Payments")
class ThirdPartyPaymentResource(
    private val lookup: ThirdPartyPaymentLookup,
    private val identity: SecurityIdentity,
    private val scopes: InitiatorScopes,
) {
    @GET
    @Path("/{initiationId}")
    @RolesAllowed("ROLE_API")
    @Authorize(action = "domestic-payment.read", resource = "#initiationId")
    @Operation(summary = "Find a third-party payment by its initiation")
    suspend fun find(@PathParam("initiationId") initiationId: UUID): Response {
        // ROLE_API is held by every service account; this endpoint is psd2-service's alone.
        if (scopes.of(identity) !is InitiatorScope.ThirdParty) throw ForbiddenException("Caller is not permitted")
        return answer(lookup.paymentOf(initiationId))
    }

    private fun answer(paymentId: UUID?): Response =
        Response.ok(ThirdPartyPaymentAnswer(if (paymentId == null) "UNKNOWN" else "FOUND", paymentId))
            .header("Cache-Control", "no-store").build()
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ThirdPartyPaymentAnswer(val outcome: String, val paymentId: UUID?)
