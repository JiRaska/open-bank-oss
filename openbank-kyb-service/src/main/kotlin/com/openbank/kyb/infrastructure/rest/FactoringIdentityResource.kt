// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.infrastructure.rest

import com.openbank.kyb.application.usecase.FactoringIdentityService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID
import java.util.concurrent.CancellationException

@Path("/api/v1/kyb/factoring-identities")
@Produces(MediaType.APPLICATION_JSON)
class FactoringIdentityResource(
    private val service: FactoringIdentityService,
    private val identity: SecurityIdentity,
) {
    @GET
    @Path("/{partyId}")
    @RolesAllowed(Roles.API)
    @Authorize(action = "kyb.factoring-identity.read")
    suspend fun read(@PathParam("partyId") partyId: UUID): Response {
        if (!ServiceAccountIdentity.isPrincipal(identity, "service-account-openbank-factoring")) {
            return response(Response.Status.FORBIDDEN)
        }
        val evidence = try {
            service.current(partyId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Do not forward party-service bodies, registration values or case details.
            return response(Response.Status.SERVICE_UNAVAILABLE)
        }
        return if (evidence == null) response(Response.Status.NOT_FOUND) else response(Response.Status.OK, evidence)
    }

    private fun response(status: Response.Status, value: Any? = null): Response =
        Response.status(status).entity(value).header(HttpHeaders.CACHE_CONTROL, "no-store").build()
}
