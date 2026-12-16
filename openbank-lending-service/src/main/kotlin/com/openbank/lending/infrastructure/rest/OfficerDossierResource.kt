// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
package com.openbank.lending.infrastructure.rest

import com.openbank.lending.application.usecase.OfficerDossierService
import com.openbank.libs.authz.Authorize
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

@Path("/api/v1/lending")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Read-only evidence for credit officers")
@RolesAllowed("ROLE_OPERATOR", "ROLE_LENDING_OFFICER", "ROLE_CREDIT_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN")
class OfficerDossierResource(private val dossiers: OfficerDossierService) {
    @GET
    @Path("/applications/{id}/officer-dossier")
    @Authorize(action = "lending.read", resource = "#id")
    @Operation(summary = "Exact persisted evidence for the officer copilot; never a model decision")
    fun dossier(@PathParam("id") id: String): Uni<Response> {
        val applicationId = runCatching { UUID.fromString(id) }.getOrNull()
            ?: return Uni.createFrom().item(notFound())
        return dossiers.dossier(applicationId).map { dossier ->
            if (dossier == null) notFound() else Response.ok(dossier).build()
        }
    }

    private fun notFound(): Response = Response.status(Response.Status.NOT_FOUND)
        .entity(mapOf("error" to "application not found"))
        .build()
}
