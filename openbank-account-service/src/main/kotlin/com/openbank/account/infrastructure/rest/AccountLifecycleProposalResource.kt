// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.`in`.CloseAccountCommand
import com.openbank.account.application.port.`in`.FreezeAccountCommand
import com.openbank.account.application.port.`in`.GetAccountQuery
import com.openbank.account.application.port.`in`.UnfreezeAccountCommand
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.FreezeOrigin
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.web.IndependentProposalGuard
import com.openbank.libs.approval.web.LifecycleDecision
import com.openbank.libs.approval.web.LifecycleDraft
import com.openbank.libs.approval.web.LifecycleReceipt
import com.openbank.libs.approval.web.LifecycleReview
import com.openbank.libs.approval.web.LifecycleState
import com.openbank.libs.approval.web.OperatorLifecycle
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.IndependentLifecycleReview
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.security.Roles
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
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** The lifecycle mutation can only run inside the independent checker disposition. */
@Path("/api/v1/accounts")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Operator lifecycle")
class AccountLifecycleProposalResource(
    private val service: AccountUseCase,
    store: ApprovalStore,
    idempotencyStore: IdempotencyStore,
    mapper: ObjectMapper,
    private val identity: SecurityIdentity,
    clock: Clock,
    restrictions: AccountRestrictionStandingService,
    @ConfigProperty(name = "openbank.account.restriction.standing-freshness", defaultValue = "PT5M")
    freshness: Duration,
) {
    private val lifecycle = OperatorLifecycle(store, mapper, clock, identity)
    private val proposals = IndependentProposalGuard(mapper, idempotencyStore, "account-lifecycle", clock)
    private val guard = AccountTransitionGuard(service, identity, clock, restrictions, freshness)

    @GET
    @Path("/{id}/lifecycle-proposals/{operation}/state")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#id")
    @Operation(summary = "Inspect the current typed transition and revision")
    suspend fun inspect(@PathParam("id") id: UUID, @PathParam("operation") operation: String): LifecycleState =
        lifecycle.inspect { guard.state(id, operation) }

    @GET
    @Path("/{id}/lifecycle-proposals/{operation}/{approvalId}/review")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#id")
    @Operation(summary = "Read the bound request as an independent checker")
    suspend fun review(
        @PathParam("id") id: UUID,
        @PathParam("operation") operation: String,
        @PathParam("approvalId") approvalId: UUID,
    ): LifecycleReview {
        if (operation !in OPERATIONS) throw NotFoundException()
        guard.requireAccess(operation)
        return lifecycle.review("operator.account.$operation", id, approvalId.toString())
    }

    @POST
    @Path("/{id}/lifecycle-proposals/freeze")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @IndependentLifecycleReview
    @Authorize(action = "account.freeze", resource = "#id")
    @Operation(summary = "Queue freeze for a distinct human (does not change status)")
    suspend fun proposeFreeze(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        draft: LifecycleDraft,
    ): Response = propose(id, "freeze", draft, idempotencyKey)

    @PATCH
    @Path("/{id}/lifecycle-proposals/freeze/{approvalId}")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @IndependentLifecycleReview
    @Authorize(action = "account.freeze", resource = "#id")
    @Operation(summary = "Decide and apply the exact reviewed freeze once")
    suspend fun decideFreeze(
        @PathParam("id") id: UUID,
        @PathParam("approvalId") approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt = decide(id, "freeze", approvalId, decision)

    @POST
    @Path("/{id}/lifecycle-proposals/unfreeze")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.unfreeze", resource = "#id")
    @Operation(summary = "Queue unfreeze for a distinct human (does not change status)")
    suspend fun proposeUnfreeze(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        draft: LifecycleDraft,
    ): Response = propose(id, "unfreeze", draft, idempotencyKey)

    @PATCH
    @Path("/{id}/lifecycle-proposals/unfreeze/{approvalId}")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.unfreeze", resource = "#id")
    @Operation(summary = "Decide and apply the exact reviewed unfreeze once")
    suspend fun decideUnfreeze(
        @PathParam("id") id: UUID,
        @PathParam("approvalId") approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt = decide(id, "unfreeze", approvalId, decision)

    @POST
    @Path("/{id}/lifecycle-proposals/close")
    @RolesAllowed(Roles.ADMIN)
    @Authorize(action = "account.close", resource = "#id")
    @Operation(summary = "Queue close for a distinct human (does not change status)")
    suspend fun proposeClose(
        @PathParam("id") id: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        draft: LifecycleDraft,
    ): Response = propose(id, "close", draft, idempotencyKey)

    @PATCH
    @Path("/{id}/lifecycle-proposals/close/{approvalId}")
    @RolesAllowed(Roles.ADMIN)
    @Authorize(action = "account.close", resource = "#id")
    @Operation(summary = "Decide and apply the exact reviewed close once")
    suspend fun decideClose(
        @PathParam("id") id: UUID,
        @PathParam("approvalId") approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt = decide(id, "close", approvalId, decision)

    private suspend fun propose(id: UUID, operation: String, draft: LifecycleDraft, key: String?): Response {
        val path = "/api/v1/accounts/$id/lifecycle-proposals/$operation"
        return proposals.replay(identity, key, path, draft, Response.Status.ACCEPTED.statusCode) {
            lifecycle.propose("operator.account.$operation", id, draft) { guard.state(id, operation) }
        }
    }

    private suspend fun decide(
        id: UUID,
        operation: String,
        approvalId: UUID,
        decision: LifecycleDecision,
    ): LifecycleReceipt {
        val request = lifecycle.review("operator.account.$operation", id, approvalId.toString())
        return lifecycle.decide(request, decision, { guard.state(id, operation) }) { checker ->
            val version = request.state.revision.toLong()
            when (operation) {
                "freeze" -> service.freezeAccount(FreezeAccountCommand(id, request.reason, checker, version))
                "unfreeze" -> service.unfreezeAccount(UnfreezeAccountCommand(id, request.reason, checker, version))
                "close" -> service.closeAccount(CloseAccountCommand(id, request.reason, checker, version))
                else -> throw NotFoundException()
            }
        }
    }

    private companion object {
        val OPERATIONS = setOf("freeze", "unfreeze", "close")
    }
}

internal class AccountTransitionGuard(
    private val service: AccountUseCase,
    private val identity: SecurityIdentity,
    private val clock: Clock,
    private val restrictions: AccountRestrictionStandingService,
    private val freshness: Duration,
) {
    fun requireAccess(operation: String) {
        if (operation == "close" && Roles.ADMIN !in identity.roles) throw NotFoundException()
    }

    suspend fun state(id: UUID, operation: String): LifecycleState {
        requireAccess(operation)
        val account = service.getAccount(GetAccountQuery(id))
        val target = when (operation) {
            "freeze" -> {
                if (account.status != AccountStatus.ACTIVE) OperatorLifecycle.conflict()
                account.freeze().status
            }

            "close" -> account.close(clock).status

            "unfreeze" -> {
                if (account.freezeOrigin != FreezeOrigin.OPERATOR) OperatorLifecycle.conflict()
                account.unfreeze().status
            }

            else -> throw NotFoundException()
        }
        // Never lift a party-imposed freeze or dispose of an asset with an active
        // or unknown legal standing. Re-read this projection at disposition too.
        if (operation != "freeze") {
            val legal = restrictions.standing(id, account.partyId, freshness)
            if (!legal.fresh || legal.standing == null || legal.activeRestrictionIds.isNotEmpty()) {
                OperatorLifecycle.conflict()
            }
        }
        return LifecycleState(account.version.toString(), account.status.name, target.name)
    }
}
