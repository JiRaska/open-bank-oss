// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.productcatalog.application.CatalogConflictException
import com.openbank.productcatalog.application.CatalogForbiddenException
import com.openbank.productcatalog.application.CatalogNotFoundException
import com.openbank.productcatalog.application.GenericCatalogService
import com.openbank.productcatalog.application.PublishSimulationEvidence
import com.openbank.productcatalog.application.PublishSimulationVerdict
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.infrastructure.security.CatalogRoles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

/**
 * ADR-0352 §11.4 / phase 5 simulation gate, read side: the verdict publish-ir would compute now
 * (preview, nothing stored) and the evidence it recorded at publication. The gate itself is enforced
 * by publish-ir; these endpoints only let Studio show it.
 */
@ApplicationScoped
@Path("/api/v2/offerings/{offeringId}/revisions/{revisionId}")
class RevisionSimulationResource(private val service: GenericCatalogService, private val identity: SecurityIdentity) {
    @POST
    @Path("/publish-simulation")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, CatalogRoles.AUTHOR)
    @Authorize(action = "catalog.author", resource = "#offeringId")
    suspend fun preview(
        @PathParam("offeringId") offeringId: UUID,
        @PathParam("revisionId") revisionId: UUID,
    ): Response {
        if (!ServiceAccountIdentity.isHumanStaff(identity)) {
            throw CatalogForbiddenException("publish simulation requires a verified human staff member")
        }
        val revision = owned(offeringId, revisionId)
        val ir = service.parseBehaviour(revision.content)
            ?: throw CatalogConflictException("revision $revisionId carries no product IR to simulate")
        return Response.ok(verdictBody(service.simulate(revision, ir))).build()
    }

    @GET
    @Path("/simulation-evidence")
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, CatalogRoles.AUTHOR, CatalogRoles.READ)
    @Authorize(action = "catalog.read", resource = "#offeringId")
    suspend fun evidence(
        @PathParam("offeringId") offeringId: UUID,
        @PathParam("revisionId") revisionId: UUID,
    ): Response {
        owned(offeringId, revisionId)
        val evidence = service.findSimulationEvidence(revisionId)
            ?: throw CatalogNotFoundException("no simulation evidence for revision $revisionId")
        return Response.ok(evidenceBody(evidence)).build()
    }

    /** Another offering's revision is reported exactly like a missing one: no cross-offering probe. */
    private suspend fun owned(offeringId: UUID, revisionId: UUID): ProductRevision {
        val revision = service.findRevision(revisionId)
        if (revision.offeringId != offeringId) throw CatalogNotFoundException("revision $revisionId not found")
        return revision
    }

    private fun evidenceBody(e: PublishSimulationEvidence): Map<String, Any?> = mapOf(
        "id" to e.id.toString(),
        "revisionId" to e.revisionId.toString(),
        "verdict" to verdictBody(e.verdict),
        "acknowledgedBy" to e.acknowledgement?.actorId,
        "acknowledgementReason" to e.acknowledgement?.reason,
        "recordedAt" to e.recordedAt.toString(),
    )

    private fun verdictBody(v: PublishSimulationVerdict): Map<String, Any?> = mapOf(
        "kind" to v.kind,
        "candidateHash" to v.candidateHash,
        "baselineRevisionId" to v.baselineRevisionId?.toString(),
        "baselineHash" to v.baselineHash,
        "valid" to v.valid,
        "identical" to v.identical,
        "changedAccounts" to v.changedAccounts,
        "thresholdCrossed" to v.thresholdCrossed,
        "materialityThreshold" to v.materialityThreshold.toPlainString(),
        "portfolioSeed" to v.portfolioSeed.toString(),
        "portfolioSize" to v.portfolioSize,
        "rangeFrom" to v.rangeFrom.toString(),
        "rangeTo" to v.rangeTo.toString(),
        "diffSha256" to v.diffSha256,
        "acknowledgementRequired" to v.acknowledgementRequired,
    )
}
