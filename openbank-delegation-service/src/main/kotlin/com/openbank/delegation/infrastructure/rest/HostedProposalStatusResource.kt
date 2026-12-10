// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.usecase.HostedProposalStatus
import com.openbank.delegation.application.usecase.HostedProposalStatusService
import com.openbank.delegation.domain.model.HostedConnectionClientSuspendedException
import com.openbank.delegation.domain.model.PaymentProposalNotFoundException
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore.HostedProposalAccess
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import java.util.UUID

@Path("/api/v1/payment-proposals/hosted/{id}/status")
@Produces(MediaType.APPLICATION_JSON)
class HostedProposalStatusResource(
    private val proposals: HostedProposalStatusService,
    private val connectRequests: McpConnectRequestStore,
    private val identity: SecurityIdentity,
) {
    @GET
    @McpTransportOnly
    @RolesAllowed("ROLE_API")
    @Authorize(action = "delegation.proposal.hosted-status", resource = "#id")
    suspend fun get(
        @PathParam("id") id: UUID,
        @QueryParam("partyId") partyId: UUID?,
        @QueryParam("mcpClientId") mcpClientId: String?,
        @QueryParam("connectionId") connectionId: UUID?,
        @QueryParam("keyThumbprint") keyThumbprint: String?,
    ): HostedProposalStatus {
        if (!ServiceAccountIdentity.isPrincipal(identity, "service-account-openbank-mcp")) {
            throw ForbiddenException("this payment-proposal operation is not available to the caller")
        }
        val party = requireNotNull(partyId) { "partyId is required" }
        val client = requireNotNull(mcpClientId) { "mcpClientId is required" }
        require(client.isNotBlank() && client.length <= CLIENT_ID_MAX) { "invalid mcpClientId" }
        val connection = requireNotNull(connectionId) { "connectionId is required" }
        require(keyThumbprint == null || JKT.matches(keyThumbprint)) { "invalid keyThumbprint" }
        requireHostedAccess(party, client, connection, keyThumbprint)
        return proposals.get(id, party, client, connection, keyThumbprint)
    }

    /** 409 CLIENT_SUSPENDED for a suspended client's connection; 404 for any other connection that may not read. */
    private suspend fun requireHostedAccess(party: UUID, client: String, connection: UUID, keyThumbprint: String?) {
        when (connectRequests.hostedPaymentProposalAccess(party, client, connection, keyThumbprint)) {
            HostedProposalAccess.ALLOWED -> Unit
            HostedProposalAccess.CLIENT_SUSPENDED -> throw HostedConnectionClientSuspendedException(connection)
            HostedProposalAccess.DENIED -> throw PaymentProposalNotFoundException()
        }
    }

    private companion object {
        const val CLIENT_ID_MAX = 255
        val JKT = Regex("^[A-Za-z0-9_-]{43}$")
    }
}
