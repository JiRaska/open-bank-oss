// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardissuance.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.cardissuance.application.port.`in`.CardStatusCommand
import com.openbank.cardissuance.application.port.`in`.CardUseCase
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.web.IndependentProposalGuard
import com.openbank.libs.approval.web.LifecycleDecision
import com.openbank.libs.approval.web.LifecycleDraft
import com.openbank.libs.approval.web.LifecycleInboxEntry
import com.openbank.libs.approval.web.LifecycleReceipt
import com.openbank.libs.approval.web.LifecycleReview
import com.openbank.libs.approval.web.LifecycleState
import com.openbank.libs.approval.web.OperatorLifecycle
import com.openbank.libs.authz.Authorize
import com.openbank.libs.idempotency.IdempotencyStore
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Clock
import java.util.UUID

/** The lifecycle mutation can only run inside the independent checker disposition. */
@Path("/api/v1/cards")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Operator lifecycle")
class CardLifecycleProposalResource(
    private val service: CardUseCase,
    store: ApprovalStore,
    idempotencyStore: IdempotencyStore,
    mapper: ObjectMapper,
    private val identity: SecurityIdentity,
    private val clock: Clock,
) {
    private val lifecycle = OperatorLifecycle(store, mapper, clock, identity)
    private val proposals = IndependentProposalGuard(mapper, idempotencyStore, "card-lifecycle", clock)

    @GET
    @Path("/lifecycle-proposals")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.list", resource = "")
    @Operation(summary = "List pending card lifecycle references for a different checker")
    suspend fun pending(): List<LifecycleInboxEntry> =
        lifecycle.pending(setOf("operator.card.block", "operator.card.cancel"))

    @GET
    @Path("/{id}/lifecycle-proposals/{operation}/state")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.read", resource = "#id")
    @Operation(summary = "Inspect the current typed transition and revision")
    suspend fun inspect(@PathParam("id") id: UUID, @PathParam("operation") operation: String): LifecycleState =
        lifecycle.inspect { state(id, operation) }

    @GET
    @Path("/{id}/lifecycle-proposals/{operation}/{approvalId}/review")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.read", resource = "#id")
    @Operation(summary = "Read the bound request as an independent checker")
    suspend fun review(
        @PathParam("id") id: UUID,
        @PathParam("operation") operation: String,
        @PathParam("approvalId") approvalId: UUID,
    ): LifecycleReview {
        if (operation !in OPERATIONS) throw NotFoundException()
        return lifecycle.review("operator.card.$operation", id, approvalId.toString())
    }

    @POST
    @Path("/{id}/lifecycle-proposals/block")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.block", resource = "#id")
    @Operation(summary = "Queue block for a distinct human (does not change status)")
    suspend fun proposeBlock(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        draft: LifecycleDraft,
    ): Response = propose(id, "block", draft, idempotencyKey)

    @PATCH
    @Path("/{id}/lifecycle-proposals/block/{approvalId}")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.block", resource = "#id")
    @Operation(summary = "Decide and apply the exact reviewed block once")
    suspend fun decideBlock(
        @PathParam("id") id: UUID,
        @PathParam("approvalId") approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt = decide(id, "block", approvalId, decision)

    @POST
    @Path("/{id}/lifecycle-proposals/cancel")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.cancel", resource = "#id")
    @Operation(summary = "Queue cancel for a distinct human (does not change status)")
    suspend fun proposeCancel(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        draft: LifecycleDraft,
    ): Response = propose(id, "cancel", draft, idempotencyKey)

    @PATCH
    @Path("/{id}/lifecycle-proposals/cancel/{approvalId}")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "card.cancel", resource = "#id")
    @Operation(summary = "Decide and apply the exact reviewed cancel once")
    suspend fun decideCancel(
        @PathParam("id") id: UUID,
        @PathParam("approvalId") approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt = decide(id, "cancel", approvalId, decision)

    private suspend fun propose(id: UUID, operation: String, draft: LifecycleDraft, key: String?): Response {
        val path = "/api/v1/cards/$id/lifecycle-proposals/$operation"
        return proposals.replay(identity, key, path, draft, Response.Status.ACCEPTED.statusCode) {
            lifecycle.propose("operator.card.$operation", id, draft) { state(id, operation) }
        }
    }

    private suspend fun decide(
        id: UUID,
        operation: String,
        approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt {
        val request = lifecycle.review("operator.card.$operation", id, approvalId.toString())
        return lifecycle.decide(request, decision, { state(id, operation) }) { checker ->
            val version = request.state.revision.toLong()
            val command = CardStatusCommand(id, request.reason, checker.toString(), version)
            when (operation) {
                "block" -> service.blockCard(command)
                "cancel" -> service.cancelCard(command)
                else -> throw NotFoundException()
            }
        }
    }

    private suspend fun state(id: UUID, operation: String): LifecycleState {
        val card = service.getCard(id) ?: throw NotFoundException()
        val target = when (operation) {
            "block" -> card.block("preview", clock.instant()).status
            "cancel" -> card.cancel(null, clock.instant()).status
            else -> throw NotFoundException()
        }
        return LifecycleState(card.lifecycleVersion.toString(), card.status.name, target.name)
    }

    private companion object {
        val OPERATIONS = setOf("block", "cancel")
    }
}
