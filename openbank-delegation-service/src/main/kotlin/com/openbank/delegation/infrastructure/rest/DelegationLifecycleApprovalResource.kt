// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.port.`in`.DecideDelegationLifecycleCommand
import com.openbank.delegation.application.port.`in`.DelegationLifecycleApprovalQuery
import com.openbank.delegation.application.port.`in`.DelegationLifecycleApprovalUseCase
import com.openbank.delegation.application.port.`in`.ProposeDelegationLifecycleCommand
import com.openbank.delegation.infrastructure.rest.dto.DecideDelegationLifecycleRequest
import com.openbank.delegation.infrastructure.rest.dto.DelegationLifecycleApprovalResponse
import com.openbank.delegation.infrastructure.rest.dto.DelegationLifecycleCapabilities
import com.openbank.delegation.infrastructure.rest.dto.ProposeDelegationLifecycleRequest
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/**
 * Operator evidence and reviewed lifecycle decisions. Staff accounts and natural persons
 * come exclusively from the verified token on both writes.
 */
@Tag(name = "Delegation lifecycle approvals")
@Path("/api/v1/delegations/approvals")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
class DelegationLifecycleApprovalResource(
    private val commands: DelegationLifecycleApprovalUseCase,
    private val queries: DelegationLifecycleApprovalQuery,
    @param:ConfigProperty(name = "openbank.delegation.lifecycle-approvals.mutations-enabled")
    private val mutationsEnabled: Boolean,
) {
    @Inject
    lateinit var identity: SecurityIdentity

    @GET
    @Path("/capabilities")
    @Authorize(action = "delegation.approval.read")
    @Operation(summary = "Read the lifecycle feature gate for a human operator")
    fun capabilities(): DelegationLifecycleCapabilities {
        requireHumanOperator()
        return DelegationLifecycleCapabilities(mutationsEnabled = mutationsEnabled, reviewedDecision = true)
    }

    @GET
    @Authorize(action = "delegation.approval.read")
    @Operation(summary = "List durable delegation lifecycle approvals (read-only)")
    suspend fun list(
        @QueryParam("state") state: ProposalState?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
    ): List<DelegationLifecycleApprovalResponse> {
        requireHumanOperator()
        return queries.list(state, limit).map(DelegationLifecycleApprovalResponse::from)
    }

    @GET
    @Path("/{approvalId}")
    @Authorize(action = "delegation.approval.read", resource = "#approvalId")
    @Operation(summary = "Get immutable lifecycle approval evidence")
    suspend fun get(@PathParam("approvalId") approvalId: UUID): DelegationLifecycleApprovalResponse {
        requireHumanOperator()
        return DelegationLifecycleApprovalResponse.from(queries.get(approvalId))
    }

    @POST
    @Authorize(action = "delegation.approval.propose", resource = "#request.delegationId")
    @Operation(summary = "Propose a bank-side lifecycle action")
    suspend fun propose(
        request: ProposeDelegationLifecycleRequest?,
        @HeaderParam("X-Request-ID") requestId: String?,
    ): Response {
        val actor = requireMutationActor()
        requireNotNull(request) { "request body is required" }
        val key = requestId?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("X-Request-ID header is required")
        val approval = commands.propose(
            ProposeDelegationLifecycleCommand(
                delegationId = request.delegationId,
                operation = request.operation,
                reason = request.reason,
                proposedBy = actor.account,
                makerPerson = checkNotNull(actor.person),
                requestKey = key,
            ),
        )
        return Response.status(Response.Status.CREATED)
            .entity(DelegationLifecycleApprovalResponse.from(approval))
            .build()
    }

    @POST
    @Path("/{approvalId}/decision")
    @Authorize(action = "delegation.approval.decide", resource = "#approvalId")
    @Operation(summary = "Decide and atomically execute a lifecycle proposal")
    suspend fun decide(
        @PathParam("approvalId") approvalId: UUID,
        request: DecideDelegationLifecycleRequest?,
    ): DelegationLifecycleApprovalResponse {
        val actor = requireMutationActor()
        requireNotNull(request) { "request body is required" }
        return DelegationLifecycleApprovalResponse.from(
            commands.decide(
                DecideDelegationLifecycleCommand(
                    approvalId = approvalId,
                    approve = requireNotNull(request.approve) { "decision is required" },
                    decidedBy = actor.account,
                    checkerPerson = checkNotNull(actor.person),
                    reviewed = request.reviewed,
                    reason = request.reason,
                ),
            ),
        )
    }

    private fun requireMutationActor(): StaffIdentity {
        if (!mutationsEnabled) {
            throw NotFoundException("delegation lifecycle approval mutations are not enabled")
        }
        val actor = StaffIdentities.from(identity.principal as? JsonWebToken)
        val knownAccount = actor.account.lowercase() !in setOf("anonymous", "unknown")
        val verified = knownAccount && actor.strongAuth && actor.person != null
        if (!ServiceAccountIdentity.isHumanStaff(identity) || !verified) {
            throw ForbiddenException("verified staff person and strong authentication required")
        }
        requireHumanOperator()
        return actor
    }

    private fun requireHumanOperator(): String {
        val actor = identity.principal.name?.trim().orEmpty()
        if (actor.isBlank() || actor.startsWith("service-account-")) {
            throw ForbiddenException("a human operator session is required")
        }
        return actor
    }
}
