// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import com.openbank.productcatalog.application.CatalogNotFoundException
import com.openbank.productcatalog.application.GenericCatalogService
import com.openbank.productcatalog.infrastructure.security.CatalogRoles
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

/** The evidence publish-ir recorded for this revision. */
@ApplicationScoped
@Path("/api/v2/offerings/{offeringId}/revisions/{revisionId}/simulation-evidence")
class RevisionSimulationEvidenceResource(private val service: GenericCatalogService) {
    @GET
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, CatalogRoles.AUTHOR, CatalogRoles.READ)
    @Authorize(action = "catalog.read", resource = "#offeringId")
    suspend fun evidence(
        @PathParam("offeringId") offeringId: UUID,
        @PathParam("revisionId") revisionId: UUID,
    ): Response {
        owned(service, offeringId, revisionId)
        val evidence = service.findSimulationEvidence(revisionId)
            ?: throw CatalogNotFoundException("no simulation evidence for revision $revisionId")
        return Response.ok(evidenceBody(evidence)).build()
    }
}
