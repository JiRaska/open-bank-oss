// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.domestic.infrastructure.rest.dto.CreateDomesticPaymentRequest
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.web.OperatorPaymentSupport
import com.openbank.libs.approval.web.PaymentProposalReceipt
import com.openbank.libs.authz.Authorize
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.math.BigDecimal
import java.util.UUID

data class OperatorPaymentDecision(val approve: Boolean?, val order: CreateDomesticPaymentRequest)

/** Park one staff instruction for an independent reviewer. No transition here originates a payment. */
@Path("/api/v1/domestic-payments/operator-proposals")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
class OperatorPaymentResource(store: ApprovalStore, mapper: ObjectMapper) {
    @Inject
    lateinit var identity: SecurityIdentity

    private val proposals = OperatorPaymentSupport(store, mapper, "operator.domestic-payment.create")

    @POST
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS")
    @Authorize(action = "domestic-payment.create")
    suspend fun propose(order: CreateDomesticPaymentRequest): Response {
        val draft = proposals.propose(identity, validate(order))
        return Response.status(Response.Status.ACCEPTED).entity(draft).build()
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
    suspend fun decide(@PathParam("id") id: UUID, request: OperatorPaymentDecision): PaymentProposalReceipt =
        proposals.decide(identity, id.toString(), validate(request.order), request.approve)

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
