// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerScope
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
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
import java.util.UUID

@Path("/api/v1/delegations/mcp-connect/customer/connections")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR")
class McpConnectCustomerConnectionResource(
    private val customerAccess: McpConnectCustomerAccess,
    private val store: McpConnectRequestStore,
    private val activity: McpConnectionActivityStore,
) {
    @GET
    @Authorize(action = "delegation.mcp-connect.customer.read")
    suspend fun connections(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): Connections = Connections(store.listConnections(customerAccess.requireCustomer(customerPartyId)))

    @POST
    @Path("/{connectionId}/revoke")
    @Authorize(action = "delegation.mcp-connect.customer.revoke")
    suspend fun revoke(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @PathParam("connectionId") connectionId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): Response {
        val party = customerAccess.requireCustomer(customerPartyId)
        requireMcpConnectIdempotencyKey(idempotencyKey, connectionId.toString())
        if (!store.revoke(party, connectionId)) throw NotFoundException()
        return Response.noContent().build()
    }

    /**
     * #16650: the connection's own activity, newest first, keyset-paged. 404 for a connection that
     * does not exist AND for one another party owns — the same answer, so the route is no existence
     * oracle. Shares the list's action: whoever may see the connection may see what it did.
     */
    @GET
    @Path("/{connectionId}/activity")
    @Authorize(action = "delegation.mcp-connect.customer.read")
    suspend fun activity(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @PathParam("connectionId") connectionId: UUID,
        @QueryParam("limit") limit: String?,
        @QueryParam("cursor") cursor: String?,
    ): ActivityPage {
        val party = customerAccess.requireCustomer(customerPartyId)
        // A String, not Int?: JAX-RS answers a non-numeric Int query parameter with its own 404,
        // which would contradict the documented 400 and read like an unknown connection.
        val size = if (limit == null) DEFAULT_ACTIVITY_LIMIT else limit.toIntOrNull() ?: 0
        require(size in 1..MAX_ACTIVITY_LIMIT) { "limit must be an integer between 1 and $MAX_ACTIVITY_LIMIT" }
        val position = cursor?.let(McpConnectionActivityStore.Cursor::decode)
        val page = activity.page(party, connectionId, size, position) ?: throw NotFoundException()
        return ActivityPage(
            page.entries.map { ActivityEntry(it.occurredAt.toString(), it.tool, it.capability, it.outcome.name) },
            page.nextCursor,
        )
    }

    data class Connections(val connections: List<McpConnectRequestStore.Connection>)

    data class ActivityEntry(val occurredAt: String, val tool: String, val capability: String, val outcome: String)

    data class ActivityPage(val entries: List<ActivityEntry>, val nextCursor: String?)

    private companion object {
        const val DEFAULT_ACTIVITY_LIMIT = 50
        const val MAX_ACTIVITY_LIMIT = 100
    }
}

@ApplicationScoped
class McpConnectCustomerAccess(
    private val identity: SecurityIdentity,
    @ConfigProperty(name = "openbank.delegation.mcp-connect-enabled", defaultValue = "false")
    private val enabled: Boolean,
) {
    fun requireCustomer(customerPartyId: UUID?): UUID {
        if (!enabled) throw NotFoundException()
        if (!ServiceAccountIdentity.isPrincipal(identity, EDGE_PRINCIPAL) || customerPartyId == null) {
            throw ForbiddenException("connect requests are reserved to the verified customer edge")
        }
        return customerPartyId
    }

    /**
     * The same gate, given a [CustomerScope] resolved by `CustomerContextResolver` (#17843): only a
     * customer-scoped call from the verified edge passes. A missing header (MissingCustomer) or a
     * non-customer scope is refused exactly like a missing header was (403), never treated as staff.
     */
    fun requireCustomer(scope: CustomerScope): UUID = requireCustomer((scope as? CustomerScope.Customer)?.partyId)

    private companion object {
        const val EDGE_PRINCIPAL = "service-account-openbank-edge"
    }
}
