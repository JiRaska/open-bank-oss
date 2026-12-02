// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.port.out.McpClientAggregate
import com.openbank.delegation.application.port.out.McpOperatorConnectionView
import com.openbank.delegation.application.usecase.McpOperatorService
import com.openbank.delegation.domain.model.BreakGlassReview
import com.openbank.delegation.domain.model.BreakGlassReviewOutcome
import com.openbank.delegation.domain.model.BreakGlassReviewState
import com.openbank.delegation.domain.model.McpClientActionApproval
import com.openbank.delegation.domain.model.McpClientActionOperation
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.libs.audit.AuditChannel
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult
import com.openbank.libs.authz.Authorize
import com.openbank.libs.governance.ProposalState
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0384 D4 — the bank's operator surface over the customer MCP channel, reached only through the
 * admin-ui BFF (ADR-0056). Three independent gates on every handler: `@RolesAllowed` (staff realm
 * role), OPA (`delegation_rest_ext.rego`: human operator/admin, every service account vetoed), and
 * [requireHumanOperator] in code, so an advisory PDP never widens it to a machine.
 *
 * The party search is by party id only: the BFF resolves a person to a party through the governed
 * party search, so no name, e-mail or IBAN ever reaches this service, a log line or an audit payload.
 * Every action writes an audit event with a closed reason code and no free text.
 */
@Tag(name = "MCP channel operator")
@Path("/api/v1/delegations/mcp-operator")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
@Suppress("TooManyFunctions") // one endpoint per operator verb
class McpOperatorResource(private val operator: McpOperatorService, private val audit: AuditEventPublisher) {
    @Inject
    lateinit var identity: SecurityIdentity

    @GET
    @Path("/clients")
    @Authorize(action = "delegation.mcpOperator.read")
    @Operation(summary = "Per-client connection aggregates and suspension state (counts only)")
    suspend fun clients(): McpClientsResponse {
        requireHumanOperator()
        return McpClientsResponse(operator.clients().map(McpClientRow::from))
    }

    @GET
    @Path("/connections")
    @Authorize(action = "delegation.mcpOperator.connections.read", resource = "#partyId")
    @Operation(summary = "One party's MCP connections, by party id resolved upstream (ADR-0228)")
    suspend fun connections(@QueryParam("partyId") partyId: UUID?): McpConnectionsResponse {
        val actor = requireHumanOperator()
        val party = requireNotNull(partyId) { "query parameter 'partyId' is required" }
        val connections = operator.connections(party)
        record(
            actor,
            "delegation.mcpOperator.connections.read",
            "party",
            party.toString(),
            mapOf("count" to connections.size),
        )
        return McpConnectionsResponse(connections)
    }

    @POST
    @Path("/connections/{connectionId}/revoke")
    @Authorize(action = "delegation.operatorRevoke", resource = "#connectionId")
    @Operation(summary = "Revoke one MCP connection immediately (single actor; only reduces access)")
    suspend fun revoke(
        @PathParam("connectionId") connectionId: UUID,
        request: McpOperatorReasonRequest?,
    ): McpRevokeResponse {
        val actor = requireHumanOperator()
        val reason = requireReason(request)
        val revoked = operator.revokeConnection(connectionId, actor, reason)
        record(
            actor,
            "delegation.operatorRevoke",
            "mcpConnection",
            connectionId.toString(),
            mapOf("reasonCode" to reason.name, "grants" to revoked),
        )
        return McpRevokeResponse(connectionId, revoked)
    }

    @POST
    @Path("/clients/{clientId}/suspend")
    @Authorize(action = "delegation.mcpClientSuspend", resource = "#clientId")
    @Operation(summary = "Kill switch: suspend a client now (single-actor break-glass, 24h independent review)")
    suspend fun suspend(
        @PathParam("clientId") clientId: String,
        request: McpOperatorReasonRequest?,
    ): McpSuspendResponse {
        val actor = requireHumanOperator()
        val reason = requireReason(request)
        val outcome = operator.suspendClient(clientId, actor, reason)
        // ADR-0047: a break-glass act is a DORA-reportable operational event; its own operation name.
        record(
            actor,
            "breakglass.mcpClientSuspend",
            "mcpClient",
            clientId,
            mapOf("reasonCode" to reason.name, "changed" to outcome.changed, "revision" to outcome.suspension.revision),
        )
        return McpSuspendResponse(
            clientId = clientId,
            state = outcome.suspension.state.name,
            revision = outcome.suspension.revision,
            changed = outcome.changed,
            reviewId = outcome.review?.id,
            reviewDueAt = outcome.review?.dueAt,
        )
    }

    @POST
    @Path("/clients/{clientId}/unsuspend-requests")
    @Authorize(action = "delegation.mcpClientUnsuspend", resource = "#clientId")
    @Operation(summary = "Propose lifting a client suspension (four-eyes before effect)")
    suspend fun proposeUnsuspend(
        @PathParam("clientId") clientId: String,
        request: McpOperatorReasonRequest?,
        @HeaderParam("X-Request-ID") requestId: String?,
    ): Response =
        propose(clientId, McpClientActionOperation.UNSUSPEND, request, requestId, "delegation.mcpClientUnsuspend")

    @POST
    @Path("/clients/{clientId}/bulk-revoke-requests")
    @Authorize(action = "delegation.mcpClientBulkRevoke", resource = "#clientId")
    @Operation(summary = "Propose revoking every grant of a client (four-eyes before effect)")
    suspend fun proposeBulkRevoke(
        @PathParam("clientId") clientId: String,
        request: McpOperatorReasonRequest?,
        @HeaderParam("X-Request-ID") requestId: String?,
    ): Response =
        propose(clientId, McpClientActionOperation.BULK_REVOKE, request, requestId, "delegation.mcpClientBulkRevoke")

    @GET
    @Path("/action-approvals")
    @Authorize(action = "delegation.mcpOperator.read")
    @Operation(summary = "Four-eyes queue for per-client actions, oldest first")
    suspend fun approvals(
        @QueryParam("state") state: ProposalState?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
    ): List<McpClientActionApprovalResponse> {
        requireHumanOperator()
        return operator.approvals(state, limit).map(McpClientActionApprovalResponse::from)
    }

    @POST
    @Path("/action-approvals/{approvalId}/decision")
    @Authorize(action = "delegation.mcpClientAction.decide", resource = "#approvalId")
    @Operation(summary = "Checker decision; an approval executes in the same transaction")
    suspend fun decide(
        @PathParam("approvalId") approvalId: UUID,
        request: McpDecisionRequest?,
    ): McpClientActionApprovalResponse {
        val actor = requireHumanOperator()
        val body = requireNotNull(request) { "request body is required" }
        val approve = requireNotNull(body.approve) { "approve is required" }
        val decided = operator.decide(approvalId, actor, approve, body.reason.orEmpty())
        record(
            actor,
            "delegation.mcpClientAction.decide",
            "mcpClient",
            decided.action.clientId,
            mapOf(
                "approvalId" to approvalId.toString(),
                "operation" to decided.action.operation.name,
                "state" to decided.state.name,
            ),
        )
        return McpClientActionApprovalResponse.from(decided)
    }

    @GET
    @Path("/breakglass-reviews")
    @Authorize(action = "delegation.mcpOperator.read")
    @Operation(summary = "Post-hoc reviews of single-actor suspensions, earliest due first")
    suspend fun reviews(
        @QueryParam("state") state: BreakGlassReviewState?,
        @QueryParam("limit") @DefaultValue("50") limit: Int,
    ): List<BreakGlassReview> {
        requireHumanOperator()
        return operator.reviews(state, limit)
    }

    @POST
    @Path("/breakglass-reviews/{reviewId}/close")
    @Authorize(action = "delegation.mcpBreakglassReview.close", resource = "#reviewId")
    @Operation(summary = "Close a break-glass review as CONFIRMED or DISPUTED (never by the suspending actor)")
    suspend fun closeReview(@PathParam("reviewId") reviewId: UUID, request: McpReviewCloseRequest?): BreakGlassReview {
        val actor = requireHumanOperator()
        val outcome = requireNotNull(request?.outcome) { "outcome is required" }
        val closed = operator.closeReview(reviewId, actor, outcome.state)
        record(
            actor,
            "delegation.mcpBreakglassReview.close",
            "mcpClient",
            closed.clientId,
            mapOf("reviewId" to reviewId.toString(), "outcome" to outcome.name),
        )
        return closed
    }

    private suspend fun propose(
        clientId: String,
        operation: McpClientActionOperation,
        request: McpOperatorReasonRequest?,
        requestId: String?,
        auditOperation: String,
    ): Response {
        val actor = requireHumanOperator()
        val reason = requireReason(request)
        val key =
            requestId?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("X-Request-ID header is required")
        val approval = operator.propose(clientId, operation, reason, actor, key)
        record(
            actor,
            "$auditOperation.propose",
            "mcpClient",
            clientId,
            mapOf(
                "approvalId" to approval.id.toString(),
                "reasonCode" to reason.name,
            ),
        )
        return Response.status(Response.Status.ACCEPTED).entity(McpClientActionApprovalResponse.from(approval)).build()
    }

    private fun requireReason(request: McpOperatorReasonRequest?): McpOperatorReasonCode =
        requireNotNull(request?.reasonCode) { "reasonCode is required" }

    private fun requireHumanOperator(): String {
        val actor = identity.principal?.name?.trim().orEmpty()
        if (actor.isBlank() || actor.startsWith("service-account-")) {
            throw ForbiddenException("a human operator session is required")
        }
        return actor
    }

    private suspend fun record(
        actor: String,
        operation: String,
        resourceType: String,
        resourceId: String,
        payload: Map<String, Any?>,
    ) {
        audit.publish(
            AuditEvent(
                actorId = actor,
                actorType = "HUMAN",
                operation = operation,
                resourceType = resourceType,
                resourceId = resourceId,
                result = AuditResult.SUCCESS,
                channel = AuditChannel.UI,
                payload = payload,
            ),
        )
    }
}

data class McpOperatorReasonRequest(val reasonCode: McpOperatorReasonCode? = null)

data class McpDecisionRequest(val approve: Boolean? = null, val reason: String? = null)

data class McpReviewCloseRequest(val outcome: BreakGlassReviewOutcome? = null)

data class McpClientRow(
    val clientId: String,
    val activeConnections: Long,
    val activeGrants: Long,
    val connectedParties: Long,
    val revokedLast30Days: Long,
    val lastConnectedAt: OffsetDateTime?,
    val suspensionState: String,
    val suspensionRevision: Long?,
    val suspensionReasonCode: String?,
    val suspendedAt: Instant?,
) {
    companion object {
        fun from(a: McpClientAggregate) = McpClientRow(
            clientId = a.clientId,
            activeConnections = a.activeConnections,
            activeGrants = a.activeGrants,
            connectedParties = a.connectedParties,
            revokedLast30Days = a.revokedLast30Days,
            lastConnectedAt = a.lastConnectedAt,
            suspensionState = a.suspension?.state?.name ?: "ACTIVE",
            suspensionRevision = a.suspension?.revision,
            suspensionReasonCode = a.suspension?.reasonCode?.name,
            suspendedAt = a.suspension?.takeIf { it.suspended }?.changedAt,
        )
    }
}

data class McpClientsResponse(val clients: List<McpClientRow>)

data class McpConnectionsResponse(val connections: List<McpOperatorConnectionView>)

data class McpRevokeResponse(val connectionId: UUID, val revokedGrants: Int)

data class McpSuspendResponse(
    val clientId: String,
    val state: String,
    val revision: Long,
    val changed: Boolean,
    val reviewId: UUID?,
    val reviewDueAt: Instant?,
)

data class McpClientActionApprovalResponse(
    val id: UUID,
    val clientId: String,
    val operation: McpClientActionOperation,
    val reasonCode: McpOperatorReasonCode,
    val state: ProposalState,
    val proposedBy: String,
    val proposedAt: Instant,
    val decidedBy: String?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val executedAt: Instant?,
) {
    companion object {
        fun from(a: McpClientActionApproval) = McpClientActionApprovalResponse(
            id = a.id,
            clientId = a.action.clientId,
            operation = a.action.operation,
            reasonCode = a.action.reasonCode,
            state = a.state,
            proposedBy = a.proposedBy,
            proposedAt = a.proposedAt,
            decidedBy = a.decidedBy,
            decidedAt = a.decidedAt,
            decisionReason = a.decisionReason,
            executedAt = a.executedAt,
        )
    }
}
