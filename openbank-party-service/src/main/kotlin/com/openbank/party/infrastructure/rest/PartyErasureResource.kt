// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import com.openbank.libs.authz.Authorize
import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureReport
import com.openbank.party.application.usecase.PartyErasureService
import com.openbank.party.domain.model.ErasureHoldReason
import com.openbank.party.domain.model.PartyErasureHold
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * Follow-up of a GDPR Art. 17 erasure and the legal holds that prevent one (#15755). The erasure
 * itself stays `DELETE /api/v1/parties/{id}`.
 */
@Path("/api/v1/parties/{id}")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Parties")
class PartyErasureResource(
    private val erasures: PartyErasureService,
    private val audit: AuditEventPublisher,
    private val identity: SecurityIdentity,
    // Optional, because an empty list is a missing value: the last module to leave one must not stop the boot.
    @ConfigProperty(name = "openbank.party.erasure.act-without-answering")
    private val silent: Optional<List<String>>,
    @ConfigProperty(name = "openbank.party.erasure.kept-by-decision")
    private val keptByDecision: Optional<List<String>>,
    @ConfigProperty(name = "openbank.party.erasure.not-handled")
    private val notHandled: Optional<List<String>>,
) {
    @GET
    @Path("/erasure")
    @RolesAllowed("ROLE_ADMIN", "ROLE_DPO", "ROLE_COMPLIANCE")
    @Authorize(action = "party.erasure.inspect", resource = "#id")
    @Operation(summary = "What each service did when this party was erased, and which have not answered")
    suspend fun status(@PathParam("id") id: UUID): PartyErasureResponse {
        val status = erasures.status(id) ?: throw NotFoundException("no erasure is recorded for party $id")
        return PartyErasureResponse(
            partyId = status.partyId,
            erasedAt = status.erasedAt,
            allExpectedAnswered = status.allExpectedAnswered,
            missing = status.missing,
            reports = status.reports.map { it.toResponse() },
            earlierReports = status.earlierReports.map { it.toResponse() },
            notCovered = ErasureNotCoveredResponse(
                actWithoutAnswering = silent.orElse(emptyList()),
                keptByDecision = keptByDecision.orElse(emptyList()),
                notHandled = notHandled.orElse(emptyList()),
            ),
            mergedParties = status.mergedParties.map {
                MergedErasureResponse(it.partyId, it.missing != null, it.missing)
            },
        )
    }

    @GET
    @Path("/erasure-holds")
    @RolesAllowed("ROLE_COMPLIANCE")
    @Authorize(action = "party.erasureHold.inspect", resource = "#id")
    @Operation(summary = "Legal holds of this party, released ones included")
    suspend fun holds(@PathParam("id") id: UUID): List<ErasureHoldResponse> = erasures.holds(id).map { it.toResponse() }

    @POST
    @Path("/erasure-holds")
    @RolesAllowed("ROLE_COMPLIANCE")
    @Authorize(action = "party.erasureHold.manage", resource = "#id")
    @Operation(summary = "Place a legal hold: the party cannot be erased until it is released")
    suspend fun place(@PathParam("id") id: UUID, req: ErasureHoldRequest?): Response {
        val reason = requireNotNull(req?.reason) { "reason is required" }
        val reference = requireNotNull(req?.reference) { "reference is required" }
        val hold = erasures.placeHold(id, reason, reference, identity.principal.name)
        record("party.erasure-hold.placed", hold)
        return Response.status(Response.Status.CREATED).entity(hold.toResponse()).build()
    }

    @POST
    @Path("/erasure-holds/{holdId}/release")
    @RolesAllowed("ROLE_COMPLIANCE")
    @Authorize(action = "party.erasureHold.manage", resource = "#id")
    @Operation(summary = "Release a legal hold")
    suspend fun release(@PathParam("id") id: UUID, @PathParam("holdId") holdId: UUID): ErasureHoldResponse {
        val hold = erasures.releaseHold(id, holdId, identity.principal.name)
            ?: throw NotFoundException("party $id has no hold $holdId")
        record("party.erasure-hold.released", hold)
        return hold.toResponse()
    }

    private suspend fun record(operation: String, hold: PartyErasureHold) = audit.publish(
        AuditEvent(
            actorId = identity.principal.name,
            actorType = "HUMAN",
            operation = operation,
            resourceType = "party",
            resourceId = hold.partyId.toString(),
            result = AuditResult.SUCCESS,
            payload = mapOf("holdId" to hold.id.toString(), "reason" to hold.reason.name),
        ),
    )

    private fun ErasureReport.toResponse() = ServiceErasureResponse(service, erasedAt, reportedAt, items)

    private fun PartyErasureHold.toResponse() =
        ErasureHoldResponse(id, reason, reference, placedBy, placedAt, releasedBy, releasedAt)
}

data class PartyErasureResponse(
    val partyId: UUID,
    val erasedAt: Instant,
    val allExpectedAnswered: Boolean,
    val missing: List<String>,
    val reports: List<ServiceErasureResponse>,
    val earlierReports: List<ServiceErasureResponse>,
    val notCovered: ErasureNotCoveredResponse,
    val mergedParties: List<MergedErasureResponse>,
)

/** Modules with personal data that this answer says nothing about. The registry erasure-handling.yaml is the source. */
data class ErasureNotCoveredResponse(
    val actWithoutAnswering: List<String>,
    val keptByDecision: List<String>,
    val notHandled: List<String>,
)

data class MergedErasureResponse(val partyId: UUID, val erased: Boolean, val missing: List<String>?)

data class ServiceErasureResponse(
    val service: String,
    val erasedAt: Instant,
    val reportedAt: Instant,
    val items: List<ErasureItem>,
)

data class ErasureHoldRequest(val reason: ErasureHoldReason? = null, val reference: String? = null)

data class ErasureHoldResponse(
    val id: UUID,
    val reason: ErasureHoldReason,
    val reference: String,
    val placedBy: String,
    val placedAt: Instant,
    val releasedBy: String?,
    val releasedAt: Instant?,
)
