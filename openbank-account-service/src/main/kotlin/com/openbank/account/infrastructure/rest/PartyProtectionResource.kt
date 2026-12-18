// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.ProtectedAccountStatusService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import java.util.UUID

/**
 * The same status for a party (Customer 360): the same human staff as [AccountProtectionResource],
 * no machine. Its own action (`account.protected.partyStatus`), kept identical to
 * account_rest_ext.rego, which vetoes every machine on `account.protected.*`.
 */
@Path("/api/v1/parties/{partyId}/protection")
@Produces(MediaType.APPLICATION_JSON)
class PartyProtectionResource(
    private val service: ProtectedAccountStatusService,
    private val identity: SecurityIdentity,
) {
    @GET
    @RolesAllowed(
        Roles.OPERATOR,
        Roles.SUPERVISOR,
        ProtectedAccountResource.LEGAL_INTAKE,
        ProtectedAccountResource.LEGAL_OFFICER,
        ProtectedAccountResource.LEGAL_APPROVER,
        ProtectedAccountResource.LEGAL_COUNSEL,
        Roles.COMPLIANCE,
        Roles.AUDITOR,
    )
    @Authorize(action = "account.protected.partyStatus", resource = "#partyId")
    @Operation(summary = "Protected-account status of one party")
    suspend fun get(@PathParam("partyId") partyId: UUID?): ProtectionStatusResponse {
        identity.requireHumanStaff()
        val id = requireNotNull(partyId) { "path parameter 'partyId' is required" }
        return service.forParty(id).toResponse()
    }
}
