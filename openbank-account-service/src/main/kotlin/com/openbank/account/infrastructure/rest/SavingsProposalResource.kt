// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.ProposalForbiddenException
import com.openbank.account.application.usecase.ProposeWithdrawalCommand
import com.openbank.account.application.usecase.SavingsProposalService
import com.openbank.account.application.usecase.WithdrawalProposalView
import com.openbank.account.domain.model.SavingsWithdrawalScaReference
import com.openbank.account.domain.model.WithdrawalProposal
import com.openbank.account.domain.model.WithdrawalProposalStatus
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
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
import java.time.OffsetDateTime
import java.util.UUID

data class ProposeWithdrawalRequest(val amountMinor: Long, val currency: String, val note: String? = null)

data class DecideProposalRequest(val approve: Boolean, val scaSessionId: UUID)

data class ProposalResponse(
    val id: UUID,
    val accountId: UUID,
    val delegatePartyId: UUID,
    val amountMinor: Long,
    val currency: String,
    val note: String?,
    val status: WithdrawalProposalStatus,
    val approvalId: String?,
    val approvalGroupId: UUID?,
    val approvalGroupRevision: Long?,
    val requiredApprovals: Int,
    val approvalsReceived: Int,
    val myDecision: String?,
    val canDecide: Boolean,
    val approveScaReference: String,
    val rejectScaReference: String,
    val createdAt: OffsetDateTime,
    val expiresAt: OffsetDateTime,
) {
    companion object {
        fun from(p: WithdrawalProposal): ProposalResponse = from(
            WithdrawalProposalView(p, approvalsReceived = 0, myDecision = null, canDecide = false),
        )

        fun from(view: WithdrawalProposalView): ProposalResponse {
            val p = view.proposal
            return ProposalResponse(
                id = p.id,
                accountId = p.accountId,
                delegatePartyId = p.delegatePartyId,
                amountMinor = p.amountMinor,
                currency = p.currency,
                note = p.note,
                status = p.status,
                approvalId = p.approvalId,
                approvalGroupId = p.approvalGroupId,
                approvalGroupRevision = p.approvalGroupRevision,
                requiredApprovals = p.requiredApprovals,
                approvalsReceived = view.approvalsReceived,
                myDecision = view.myDecision?.name,
                canDecide = view.canDecide,
                approveScaReference = SavingsWithdrawalScaReference.of(p.id, approve = true),
                rejectScaReference = SavingsWithdrawalScaReference.of(p.id, approve = false),
                createdAt = p.createdAt,
                expiresAt = p.expiresAt,
            )
        }
    }
}

/**
 * Propose-only withdrawal flow (ADR-0232 D8 / AC8): the delegate proposes, the owner
 * is decided by the owner or an exact SOLE representative with their own SCA, then the approval
 * emits the executable event. The proposing delegate can never self-approve and never executes.
 *
 * ## Who the caller is comes from the edge, never from the request
 *
 * Every party id these endpoints act on is read from [CustomerContext.HEADER],
 * which customer-edge stamps with the caller's validated party. It used to arrive as a query
 * parameter (`decidedByPartyId`) and a body field (`delegatePartyId`), which made the service's
 * own guard — `account.partyId != decidedByPartyId`, "only the owner may decide" — a comparison
 * between database state and a value the caller chose. That is defect C3 of the #3164 P0 chain,
 * and `AccountResource` two files away already reads the caller this way.
 *
 * The SCA check (`verifyOwnerSca`) did stop the obvious abuse, because it demands a COMPLETED
 * challenge belonging to the owner. But that made SCA the *authentication*, not the second
 * factor, and it was the only thing left standing.
 *
 * The header is REQUIRED on propose, decide and cancel: those are customer actions, and an
 * unattributable one must not resolve to "whoever the body says". The list used to treat a
 * missing header as the operator inbox; customer-edge is granted `account.read`, so the
 * verified token now decides that (#17843).
 */
@Path("/api/v1/accounts/{accountId}/savings-goal/delegation/proposals")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class SavingsProposalResource(
    private val proposalService: SavingsProposalService,
    private val customerContext: CustomerContextResolver,
) {

    @POST
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "Propose a savings-goal withdrawal (delegate maker; 202 + approvalId)")
    suspend fun propose(
        @PathParam("accountId") accountId: UUID,
        @HeaderParam(CustomerContext.HEADER) callerPartyId: UUID?,
        request: ProposeWithdrawalRequest?,
    ): Response {
        requireNotNull(request) { "request body is required" }
        val created = proposalService.propose(
            ProposeWithdrawalCommand(
                accountId = accountId,
                delegatePartyId = caller(customerContext.scope(callerPartyId), callerPartyId),
                amountMinor = request.amountMinor,
                currency = request.currency,
                note = request.note,
            ),
        )
        return Response.status(202)
            .entity(mapOf("proposal" to ProposalResponse.from(created.proposal), "approvalId" to created.approvalId))
            .build()
    }

    @GET
    @RolesAllowed(Roles.API, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "List withdrawal proposals for the account (the owner's inbox)")
    suspend fun list(
        @PathParam("accountId") accountId: UUID,
        @QueryParam("status") status: WithdrawalProposalStatus?,
        @HeaderParam(CustomerContext.HEADER) callerPartyId: UUID?,
    ): List<ProposalResponse> {
        // Absence of the header used to mean "operator inbox". Customer-edge holds
        // ROLE_OPERATOR and is granted account.read, so that reading let a customer-acting
        // token list every proposal on the account (#17843).
        val scope = customerContext.scope(callerPartyId)
        if (scope is CustomerScope.MissingCustomer) {
            throw ProposalForbiddenException(
                "${CustomerContext.HEADER} is required — a customer-acting caller cannot read the operator inbox",
            )
        }
        val visibleTo = (scope as? CustomerScope.Customer)?.partyId
        return proposalService.listForAccount(accountId, status, visibleTo).map { ProposalResponse.from(it) }
    }

    @POST
    @Path("/{proposalId}/decide")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.authorize", resource = "#accountId")
    @Operation(summary = "Owner or sole representative decides — identity- and SCA-bound")
    suspend fun decide(
        @PathParam("accountId") accountId: UUID,
        @PathParam("proposalId") proposalId: UUID,
        @HeaderParam(CustomerContext.HEADER) callerPartyId: UUID?,
        request: DecideProposalRequest?,
    ): ProposalResponse {
        requireNotNull(request) { "request body is required" }
        return ProposalResponse.from(
            proposalService.decide(
                accountId,
                proposalId,
                caller(customerContext.scope(callerPartyId), callerPartyId),
                request.approve,
                request.scaSessionId,
            ),
        )
    }

    @DELETE
    @Path("/{proposalId}")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "account.read", resource = "#accountId")
    @Operation(summary = "Delegate cancels their own PENDING proposal")
    suspend fun cancel(
        @PathParam("accountId") accountId: UUID,
        @PathParam("proposalId") proposalId: UUID,
        @HeaderParam(CustomerContext.HEADER) callerPartyId: UUID?,
    ): ProposalResponse = ProposalResponse.from(
        proposalService.cancel(
            accountId,
            proposalId,
            caller(customerContext.scope(callerPartyId), callerPartyId),
        ),
    )

    /** Fail closed: a call with no attributable caller is refused, never defaulted. */
    private fun caller(scope: CustomerScope, callerPartyId: UUID?): UUID {
        if (scope is CustomerScope.MissingCustomer || callerPartyId == null) {
            throw ProposalForbiddenException(
                "${CustomerContext.HEADER} is required — the caller's party cannot come from the request",
            )
        }
        return callerPartyId
    }
}
