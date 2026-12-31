// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.domestic.infrastructure.rest.dto.CreateDomesticPaymentRequest
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.web.IndependentProposalGuard
import com.openbank.libs.approval.web.OperatorPaymentSupport
import com.openbank.libs.approval.web.PaymentProposalReceipt
import com.openbank.libs.authz.Authorize
import com.openbank.libs.idempotency.IdempotencyStore
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.Response.Status
import java.math.BigDecimal
import java.util.UUID

data class OperatorPaymentDecision(val approve: Boolean?, val order: CreateDomesticPaymentRequest)

/** Park one staff instruction for an independent reviewer. No transition here originates a payment. */
@Path("/api/v1/domestic-payments/operator-proposals")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
class OperatorPaymentResource(store: ApprovalStore, mapper: ObjectMapper, idempotencyStore: IdempotencyStore) {
    @Inject
    lateinit var identity: SecurityIdentity

    private val guard = IndependentProposalGuard(mapper, idempotencyStore, "domestic-payment")
    private val proposals = OperatorPaymentSupport(store, mapper, "operator.domestic-payment.create")

    @POST
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    @Authorize(action = "domestic-payment.create")
    suspend fun propose(
        order: CreateDomesticPaymentRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val instruction = validate(order)
        val path = "/api/v1/domestic-payments/operator-proposals"
        return guard.replay(identity, idempotencyKey, path, instruction, Status.ACCEPTED.statusCode) {
            proposals.propose(identity, instruction)
        }
    }

    @GET
    @Path("/{id}")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    @Authorize(action = "domestic-payment.approval.read", resource = "#id")
    suspend fun inspect(@PathParam("id") id: UUID): PaymentProposalReceipt = proposals.inspect(identity, id.toString())

    @POST
    @Path("/{id}/decision")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    @Authorize(action = "domestic-payment.approval.decide", resource = "#id")
    suspend fun decide(
        @PathParam("id") id: UUID,
        request: OperatorPaymentDecision,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        requireNotNull(request.approve) { "approve is required" }
        val instruction = validate(request.order)
        val path = "/api/v1/domestic-payments/operator-proposals/$id/decision"
        return guard.replay(identity, idempotencyKey, path, request, Status.OK.statusCode) {
            proposals.decide(identity, id.toString(), instruction, request.approve)
        }
    }

    private fun validate(order: CreateDomesticPaymentRequest): CreateDomesticPaymentRequest {
        require(order.initiationOrigin == null && order.endToEndId == null)
        require(order.debtorName.isNotBlank() && order.creditorName.isNotBlank())
        require(order.currency == "CZK" && order.transferScope in setOf("OWN_ACCOUNTS", "INTERNAL_CLIENT"))
        require(order.priority in setOf("STANDARD", "INSTANT") && order.technicalAccountCode == null)
        require(order.customerSubmissionScope == null && order.statementLabel == null)
        require(
            order.debtorAccountNumber != order.creditorAccountNumber || order.debtorBankCode != order.creditorBankCode,
        )
        val value = requireNotNull(order.amount)
        require(value.signum() > 0 && value <= BigDecimal("2500000"))
        // Parse the rail's native command before parking. Do not call the payment use case.
        order.toCommand("operator-proposal")
        return order
    }
}
