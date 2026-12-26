// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.rest

import com.openbank.dispute.application.port.`in`.*
import com.openbank.dispute.domain.model.*
import com.openbank.libs.authz.Authorize
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

@Path("/api/v1/disputes")
// Dispute list/read also admit ROLE_AUDITOR: admin-ui gates /disputes on `compliance:view`
// (ADMIN, COMPLIANCE, AUDITOR) and dispute_rest_ext.rego `dispute-auditor-read` grants exactly
// these two read actions. Writes keep their own, narrower role lists.
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Disputes", description = "Dispute and chargeback management")
@RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
class DisputeResource(
    private val openUseCase: OpenDisputeUseCase,
    private val updateUseCase: UpdateDisputeUseCase,
    private val getUseCase: GetDisputeUseCase,
) {
    @Inject
    lateinit var identity: SecurityIdentity

    @POST
    @Operation(summary = "Open a new dispute")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    fun open(request: OpenDisputeRequest): Uni<Response> =
        openUseCase.open(request).map { Response.status(201).entity(CustomerDispute.of(it)).build() }

    @GET
    @Authorize(action = "dispute.list")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API", "ROLE_AUDITOR")
    @Operation(summary = "List disputes by status")
    fun list(@QueryParam("status") status: String?): Uni<List<Dispute>> = if (status != null) {
        getUseCase.listByStatus(DisputeStatus.valueOf(status))
    } else {
        getUseCase.listByStatus(DisputeStatus.OPEN)
    }

    @GET
    @Path("/{id}")
    @Authorize(action = "dispute.read", resource = "#id")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API", "ROLE_AUDITOR")
    @Operation(summary = "Get dispute by ID")
    fun get(@PathParam("id") id: UUID): Uni<Response> =
        getUseCase.getDispute(id).map { it?.let { d -> Response.ok(d).build() } ?: Response.status(404).build() }

    @GET
    @Path("/reference/{ref}")
    @Authorize(action = "dispute.read", resource = "#ref")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API", "ROLE_AUDITOR")
    @Operation(summary = "Get dispute by reference")
    fun getByRef(@PathParam("ref") ref: String): Uni<Response> =
        getUseCase.getByReference(ref).map { it?.let { d -> Response.ok(d).build() } ?: Response.status(404).build() }

    @GET
    @Path("/account/{accountId}")
    @Authorize(action = "dispute.list", resource = "#accountId")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API", "ROLE_AUDITOR")
    @Operation(summary = "List disputes for an account, as its customer may see them")
    fun listByAccount(@PathParam("accountId") accountId: UUID): Uni<List<CustomerDispute>> =
        getUseCase.listByAccount(accountId).map { it.map(CustomerDispute::of) }

    @PUT
    @Path("/{id}")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "dispute.update", resource = "#id")
    @Operation(summary = "Update dispute status/resolution")
    fun update(@PathParam("id") id: UUID, request: UpdateDisputeRequest): Uni<Response> =
        answer(updateUseCase.update(id, request))

    @POST
    @Path("/{id}/evidence")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Operation(summary = "Add evidence to a dispute")
    fun addEvidence(@PathParam("id") id: UUID, evidence: DisputeEvidence): Uni<Response> =
        updateUseCase.addEvidence(id, evidence).map { Response.status(201).entity(it).build() }

    @POST
    @Path("/{id}/withdraw")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "dispute.withdraw", resource = "#id")
    @Operation(summary = "Withdraw a dispute nobody has decided yet")
    fun withdraw(@PathParam("id") id: UUID): Uni<Response> = answer(updateUseCase.withdraw(id, identity.principal.name))

    @POST
    @Path("/{id}/escalate")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "dispute.escalate", resource = "#id")
    @Operation(summary = "Escalate a dispute")
    fun escalate(@PathParam("id") id: UUID): Uni<Response> = answer(updateUseCase.escalate(id, identity.principal.name))

    @POST
    @Path("/{id}/resolve")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "dispute.resolve", resource = "#id")
    @Operation(
        summary = "Record a dispute's remediation outcome",
        description = "Evidence-backed resolution (UPHELD/REJECTED/PARTIAL, ADR-0117). An " +
            "UPHELD or PARTIAL outcome emits a dispute.remediation_requested event; for an " +
            "unauthorised payment only after a second person approves the refund.",
    )
    fun resolve(@PathParam("id") id: UUID, request: ResolveDisputeRequest): Uni<Response> =
        answer(updateUseCase.resolve(id, request, identity.principal.name))

    @GET
    @Path("/{id}/timeline")
    @Authorize(action = "dispute.read", resource = "#id")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API", "ROLE_AUDITOR")
    @Operation(summary = "Get dispute timeline")
    fun getTimeline(@PathParam("id") id: UUID): Uni<List<DisputeTimelineEvent>> = getUseCase.getTimeline(id)

    @GET
    @Path("/{id}/evidence")
    @Authorize(action = "dispute.read", resource = "#id")
    @RolesAllowed("ROLE_VIEWER", "ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API", "ROLE_AUDITOR")
    @Operation(summary = "Get dispute evidence")
    fun getEvidence(@PathParam("id") id: UUID): Uni<List<DisputeEvidence>> = getUseCase.getEvidence(id)

    @GET
    @Path("/{id}/evidence/verify")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_API")
    @Authorize(action = "dispute.read", resource = "#id")
    @Operation(summary = "Walk and verify a dispute's evidence hash chain (ADR-0117/ADR-0133 pattern)")
    fun verifyEvidenceChain(@PathParam("id") id: UUID): Uni<EvidenceChainVerification> =
        getUseCase.verifyEvidenceChain(id)
}
