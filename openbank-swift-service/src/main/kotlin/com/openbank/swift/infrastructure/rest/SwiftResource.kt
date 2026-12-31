// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.libs.security.StaffIdentities
import com.openbank.swift.application.port.`in`.SwiftUseCase
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.infrastructure.rest.dto.SendSwiftRequest
import com.openbank.swift.infrastructure.rest.dto.toResponse
import com.openbank.swift.infrastructure.rest.dto.toView
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

@Path("/api/v1/swift")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class SwiftResource(
    private val useCase: SwiftUseCase,
    private val identity: SecurityIdentity,
    private val customerContext: CustomerContextResolver,
) {
    @POST
    @RolesAllowed(Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)
    @Authorize(action = "swift.send", resource = "")
    suspend fun send(
        request: SendSwiftRequest?,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: String?,
    ): Response {
        // A JSON `null` body deserialises to null despite the non-nullable Kotlin type, so the
        // first field access threw NPE and this answered 500 (#3038). libs-runtime maps
        // IllegalArgumentException to 400.
        requireNotNull(request) { "request body is required" }
        // #11604: the kernel Money is built here, BEFORE the use case looks up the idempotency
        // key — a refused amount/currency consumes no key and persists nothing. The refusal is
        // libs-runtime's InvalidMoneyExceptionMapper (400 AMOUNT_SCALE_EXCEEDED /
        // CURRENCY_UNSUPPORTED / VALIDATION_ERROR, field named, value never echoed).
        val customer = customerContext.scope(uuidOrNull(customerPartyId)).customerPartyIdOrNull
        val command = request.toCommand().copy(
            customerPartyId = customer.takeIf { sentByEdge() },
            createdBy = identity.principal.name,
            createdByPerson = StaffIdentities.from(identity.principal as? JsonWebToken).person,
        )
        return Response.status(201).entity(useCase.send(command).toView()).build()
    }

    /** The header names the customer only when customer-edge itself sent it. From anyone else it is ignored. */
    private fun sentByEdge(): Boolean = ServiceAccountIdentity.isPrincipal(identity, EDGE_PRINCIPAL)

    private fun uuidOrNull(value: String?): UUID? = value?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    @GET
    @Path("/messages")
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)
    @Authorize(action = "swift.list", resource = "")
    suspend fun listAll() = useCase.listAll().map { it.toResponse() }

    @GET
    @Path("/{id}")
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)
    @Authorize(action = "swift.read", resource = "#id")
    suspend fun get(@PathParam("id") id: UUID) = useCase.getById(id)?.toView() ?: throw NotFoundException()

    @GET
    @Path("/status/{status}")
    @RolesAllowed(Roles.VIEWER, Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)
    @Authorize(action = "swift.list", resource = "")
    suspend fun listByStatus(@PathParam("status") status: SwiftStatus) =
        useCase.listByStatus(status).map { it.toView() }

    @POST
    @Path("/{id}/ack")
    @RolesAllowed(Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)
    @Authorize(action = "swift.acknowledge", resource = "#id")
    suspend fun ack(@PathParam("id") id: UUID, body: Map<String, String>?) =
        useCase.acknowledge(id, body?.get("ackRef") ?: "").toView()

    @POST
    @Path("/{id}/reject")
    @RolesAllowed(Roles.OPERATOR, Roles.PAYMENTS, Roles.ADMIN)
    @Authorize(action = "swift.reject", resource = "#id")
    suspend fun reject(@PathParam("id") id: UUID, body: Map<String, String>?) =
        useCase.reject(id, body?.get("reason") ?: "").toView()

    private companion object {
        const val EDGE_PRINCIPAL = "service-account-openbank-edge"
    }
}
