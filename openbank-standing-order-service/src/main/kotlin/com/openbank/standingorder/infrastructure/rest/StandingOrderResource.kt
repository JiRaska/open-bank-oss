// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.standingorder.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.CustomerScope
import com.openbank.standingorder.application.port.`in`.CreateStandingOrderCommand
import com.openbank.standingorder.application.port.`in`.StandingOrderUseCase
import com.openbank.standingorder.infrastructure.rest.dto.CreateStandingOrderRequest
import com.openbank.standingorder.infrastructure.rest.dto.toResponse
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.ForbiddenException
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
import java.util.UUID

@Path("/api/v1/standing-orders")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class StandingOrderResource(
    private val useCase: StandingOrderUseCase,
    private val customerContext: CustomerContextResolver,
) {

    @POST
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun create(
        req: CreateStandingOrderRequest,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val scope = customerContext.scope(customerPartyId)
        if (scope is CustomerScope.MissingCustomer) throw ForbiddenException()
        if (scope is CustomerScope.Customer && scope.partyId != req.partyId) {
            throw ForbiddenException()
        }
        val order = useCase.create(
            CreateStandingOrderCommand(
                req.idempotencyKey, req.partyId, req.debitAccountId,
                req.debtorIban, req.debtorName,
                req.creditorIban, req.creditorName, req.creditorBic,
                req.amountMinorUnits, req.currency, req.frequency, req.paymentType,
                req.remittanceInfo, req.startDate, req.endDate,
                replacesStandingOrderId = req.replacesStandingOrderId,
            ),
        )
        return Response.status(HTTP_CREATED).entity(order.toResponse()).build()
    }

    @GET
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun listAll(@HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?) =
        customerContext.scope(customerPartyId).let { scope ->
            // The unfiltered collection is the staff surface. A customer-acting caller, with or
            // without the header, must not read every party's payment schedule.
            if (scope !is CustomerScope.Unscoped) throw ForbiddenException()
            useCase.listAll().map { it.toResponse() }
        }

    @GET
    @Path("/{id}")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun get(@PathParam("id") id: UUID, @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?) =
        customerContext.scope(customerPartyId).let { scope ->
            val order = useCase.getById(id) ?: throw NotFoundException()
            scope.requireOwnership(order.partyId)
            order.toResponse()
        }

    @GET
    @Path("/party/{partyId}")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun listByParty(
        @PathParam("partyId") partyId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ) = customerContext.scope(customerPartyId).let { scope ->
        scope.requireOwnership(partyId)
        useCase.listByParty(partyId).map { it.toResponse() }
    }

    @POST
    @Path("/{id}/pause")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "standingOrder.pause", resource = "#id")
    suspend fun pause(@PathParam("id") id: UUID, @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?) =
        customerContext.scope(customerPartyId).let { scope ->
            useCase.pause(id, ownedActor(id, scope)).toResponse()
        }

    @POST
    @Path("/{id}/resume")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun resume(@PathParam("id") id: UUID, @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?) =
        customerContext.scope(customerPartyId).let { scope ->
            useCase.resume(id, ownedActor(id, scope)).toResponse()
        }

    @DELETE
    @Path("/{id}")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun cancel(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        val scope = customerContext.scope(customerPartyId)
        useCase.cancel(id, ownedActor(id, scope))
        return Response.noContent().build()
    }

    @PATCH
    @Path("/{id}/record-execution")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun recordExecution(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        // Rail bookkeeping is not a customer action. The due consumer calls the use case
        // in-process; a customer-acting token must not mark an order executed or failed.
        if (customerContext.scope(customerPartyId) !is CustomerScope.Unscoped) throw ForbiddenException()
        return Response.ok(useCase.confirmExecution(id).toResponse()).build()
    }

    @PATCH
    @Path("/{id}/record-failure")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun recordFailure(
        @PathParam("id") id: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
    ): Response {
        if (customerContext.scope(customerPartyId) !is CustomerScope.Unscoped) throw ForbiddenException()
        return Response.ok(useCase.recordFailure(id).toResponse()).build()
    }

    /**
     * Customer-edge used to be trusted to check ownership before pause, resume and cancel.
     * The edge holds ROLE_OPERATOR, and resume/cancel never consult OPA, so a direct call
     * with the edge token could change any order. Scope comes from the verified token
     * (#17843): a customer-acting caller without the header is refused, and a header that
     * names another party does not see the order.
     */
    private suspend fun ownedActor(id: UUID, scope: CustomerScope): String {
        if (scope is CustomerScope.MissingCustomer) throw ForbiddenException()
        val order = useCase.getById(id) ?: throw NotFoundException()
        scope.requireOwnership(order.partyId)
        return (scope as? CustomerScope.Customer)?.partyId?.toString() ?: "system"
    }

    private companion object {
        const val HTTP_CREATED = 201
    }
}
