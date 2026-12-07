// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.usecase.McpSpendingMandateService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0400 D5 — the customer ends ONE account's MCP scope earlier, without disconnecting the
 * assistant. Verified customer edge only (same gate as the mandate routes); never later than the
 * current end, so no SCA is needed.
 */
@Path("/api/v1/delegations/mcp/grants/{grantId}/validity")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR")
class McpGrantValidityResource(
    private val customerAccess: McpConnectCustomerAccess,
    private val customerContext: CustomerContextResolver,
    private val mandates: McpSpendingMandateService,
) {
    @PUT
    @Authorize(action = "delegation.mcp-mandate.customer.write")
    suspend fun shorten(
        @PathParam("grantId") grantId: UUID,
        @HeaderParam(CustomerContext.HEADER) customerPartyId: UUID?,
        body: ValidityRequest?,
    ): ValidityView {
        val party = customerAccess.requireCustomer(customerContext.scope(customerPartyId))
        val validTo = requireNotNull(requireNotNull(body) { "body is required" }.validTo) { "validTo is required" }
        val grant = mandates.shortenValidity(party, grantId, validTo)
        return ValidityView(grant.id, requireNotNull(grant.validTo))
    }

    data class ValidityRequest(val validTo: OffsetDateTime?)

    data class ValidityView(val grantId: UUID, val validTo: OffsetDateTime)
}
