// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.security.Roles
import com.openbank.libs.security.StaffIdentities
import com.openbank.swift.application.usecase.DecideDispatchResolution
import com.openbank.swift.application.usecase.ProposeDispatchResolution
import com.openbank.swift.application.usecase.SwiftDispatchResolutionService
import com.openbank.swift.domain.model.DispatchResolution
import com.openbank.swift.domain.model.DispatchResolutionStatus
import com.openbank.swift.domain.model.SchemeAnswer
import com.openbank.swift.domain.model.UnrelatedDebit
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant
import java.util.UUID

data class ProposeDispatchResolutionRequest(val answer: SchemeAnswer? = null, val evidenceReference: String? = null)

data class DecideDispatchResolutionRequest(
    val approve: Boolean? = null,
    val note: String? = null,
    val noManualBooking: Boolean? = null,
    val unrelatedDebits: List<UnrelatedDebitRequest?>? = null,
)

/** A debit that looks like the payment but is another one, and how the decider knows. */
data class UnrelatedDebitRequest(val transactionId: UUID? = null, val reason: String? = null)

data class DispatchResolutionResponse(
    val id: UUID,
    val messageId: UUID,
    val answer: SchemeAnswer,
    val evidenceReference: String,
    val schemeDispatchedAt: Instant,
    val status: DispatchResolutionStatus,
    val proposedBy: String,
    val proposedAt: Instant,
    val decidedBy: String?,
    val decidedAt: Instant?,
    val decisionNote: String?,
    val unrelatedDebits: List<UnrelatedDebit>,
)

/**
 * What the scheme answered about an MT103 that may have been sent (#15724): one operator records it, a
 * different one decides. `@Path` sits directly above the class on purpose (#3371).
 */
@Path("/api/v1/swift/{id}/dispatch-resolutions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class DispatchResolutionResource(
    private val resolutions: SwiftDispatchResolutionService,
    private val identity: SecurityIdentity,
) {
    @POST
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "swift.dispatch-resolution.propose", resource = "#id")
    suspend fun propose(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") key: String?,
        request: ProposeDispatchResolutionRequest?,
    ): Response {
        require(!key.isNullOrBlank()) { "header 'Idempotency-Key' is required" }
        require(key.length <= MAX_KEY_LENGTH) { "header 'Idempotency-Key' is longer than $MAX_KEY_LENGTH" }
        val stored = resolutions.propose(
            ProposeDispatchResolution(
                messageId = id,
                answer = requireNotNull(request?.answer) { "answer is required" },
                evidenceReference = requireNotNull(request?.evidenceReference) { "evidenceReference is required" },
                actor = actor(),
                idempotencyKey = key,
            ),
        )
        return Response.status(Response.Status.CREATED).entity(stored.toResponse()).build()
    }

    @GET
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "swift.dispatch-resolution.read", resource = "#id")
    suspend fun list(@PathParam("id") id: UUID): List<DispatchResolutionResponse> =
        resolutions.list(id).map { it.toResponse() }

    @PATCH
    @Path("/{resolutionId}")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "swift.dispatch-resolution.decide", resource = "#id")
    suspend fun decide(
        @PathParam("id") id: UUID,
        @PathParam("resolutionId") resolutionId: UUID,
        request: DecideDispatchResolutionRequest?,
    ): DispatchResolutionResponse = resolutions.decide(
        DecideDispatchResolution(
            messageId = id,
            resolutionId = resolutionId,
            approve = requireNotNull(request?.approve) { "approve is required" },
            note = requireNotNull(request?.note) { "note is required" },
            noManualBooking = request?.noManualBooking == true,
            actor = actor(),
            unrelatedDebits = request?.unrelatedDebits.orEmpty().map {
                UnrelatedDebit(
                    transactionId = requireNotNull(it?.transactionId) { "unrelatedDebits.transactionId is required" },
                    reason = requireNotNull(it?.reason) { "unrelatedDebits.reason is required" },
                )
            },
        ),
    ).toResponse()

    /** From the verified token only. Without a token there is no person id, and the service refuses. */
    private fun actor(): StaffIdentity =
        StaffIdentities.from(identity.principal as? JsonWebToken).copy(account = identity.principal.name)

    private companion object {
        const val MAX_KEY_LENGTH = 128
    }
}

private fun DispatchResolution.toResponse() = DispatchResolutionResponse(
    id = id,
    messageId = messageId,
    answer = answer,
    evidenceReference = evidenceReference,
    schemeDispatchedAt = schemeDispatchedAt,
    status = status,
    proposedBy = proposedBy,
    proposedAt = proposedAt,
    decidedBy = decidedBy,
    decidedAt = decidedAt,
    decisionNote = decisionNote,
    unrelatedDebits = unrelatedDebits,
)
