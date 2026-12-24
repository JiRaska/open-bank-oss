// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.infrastructure.rest

import com.openbank.dispute.application.port.`in`.RefundUseCase
import com.openbank.dispute.domain.model.CorrectClaimRequest
import com.openbank.dispute.domain.model.Dispute
import com.openbank.dispute.domain.model.ManualRefundRequest
import com.openbank.dispute.domain.model.ReviewedRefund
import com.openbank.libs.authz.Authorize
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/** Staff decisions about the refund of an unauthorised payment (#15759). Never open to machines. */
@Path("/api/v1/disputes/{id}/refund")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Disputes", description = "Dispute and chargeback management")
@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
class DisputeRefundResource(private val refunds: RefundUseCase, private val identity: SecurityIdentity) {

    @POST
    @Path("/approve")
    @Authorize(action = "dispute.refund.approve", resource = "#id")
    @Operation(summary = "Approve the refund another person decided")
    fun approve(@PathParam("id") id: UUID, reviewed: ReviewedRefund?): Uni<Response> =
        withRevision(reviewed) { refunds.approve(id, it, identity.principal.name) }

    @POST
    @Path("/correct")
    @Authorize(action = "dispute.refund.correct", resource = "#id")
    @Operation(summary = "Correct the claimed amount and currency on the same dispute")
    fun correct(@PathParam("id") id: UUID, request: CorrectClaimRequest): Uni<Response> =
        answer(Uni.createFrom().deferred { refunds.correctClaim(id, request, identity.principal.name) })

    @POST
    @Path("/manual-payment")
    @Authorize(action = "dispute.refund.recordManual", resource = "#id")
    @Operation(summary = "Record that a refund handed over to staff was paid; another person must confirm it")
    fun recordManualPayment(@PathParam("id") id: UUID, request: ManualRefundRequest): Uni<Response> =
        answer(
            Uni.createFrom().deferred {
                refunds.recordManualPayment(id, request.reference, identity.principal.name)
            },
        )

    @POST
    @Path("/manual-payment/confirm")
    @Authorize(action = "dispute.refund.confirmManual", resource = "#id")
    @Operation(summary = "Confirm the manual payment another person recorded")
    fun confirmManualPayment(@PathParam("id") id: UUID, reviewed: ReviewedRefund?): Uni<Response> =
        withRevision(reviewed) { refunds.confirmManualPayment(id, it, identity.principal.name) }

    private fun withRevision(reviewed: ReviewedRefund?, confirm: (Int) -> Uni<Dispute?>): Uni<Response> {
        val revision = reviewed?.revision ?: return Uni.createFrom().item(
            refusal(Response.Status.BAD_REQUEST.statusCode, IllegalArgumentException("revision is required")),
        )
        return answer(confirm(revision))
    }
}

private const val UNPROCESSABLE_ENTITY = 422

/**
 * 404 for an unknown dispute, 422 for a decision that breaks a rule, 409 for one that comes at the wrong time.
 * A call that checks its arguments before it returns a Uni must be deferred, or its refusal passes by.
 */
internal fun answer(result: Uni<out Dispute?>): Uni<Response> = result
    .map { dispute -> dispute?.let { Response.ok(it).build() } ?: Response.status(Response.Status.NOT_FOUND).build() }
    .onFailure(IllegalArgumentException::class.java).recoverWithItem { e -> refusal(UNPROCESSABLE_ENTITY, e) }
    .onFailure(IllegalStateException::class.java).recoverWithItem { e ->
        refusal(Response.Status.CONFLICT.statusCode, e)
    }

private fun refusal(status: Int, error: Throwable): Response =
    Response.status(status).entity(mapOf("error" to error.message)).build()
