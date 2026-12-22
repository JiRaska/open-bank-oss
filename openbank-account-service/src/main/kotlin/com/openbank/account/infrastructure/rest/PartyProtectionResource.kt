// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.ProtectedAccountStatusService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import java.util.UUID

/**
 * The same status for a party: staff (Customer 360) plus exactly ONE machine — customer-edge's own
 * client, which shows customers their own protected account and enforces party ownership itself.
 * Its own action (`account.protected.partyStatus`) so the machine grant in account_rest_ext.rego
 * cannot reach the per-account read or any other `account.protected.*` action.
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
        Roles.API,
    )
    @Authorize(action = "account.protected.partyStatus", resource = "#partyId")
    @Operation(summary = "Protected-account status of one party")
    suspend fun get(@PathParam("partyId") partyId: UUID?): ProtectionStatusResponse {
        val staff = ServiceAccountIdentity.isHumanStaff(identity)
        if (!staff && ServiceAccountIdentity.verifiedClientId(identity) != CUSTOMER_EDGE_CLIENT) {
            throw ForbiddenException("protection status requires staff or the customer-edge client")
        }
        // ROLE_API alone admits only the edge client; a person holding just ROLE_API is not staff here.
        if (staff && identity.roles.none { it in STAFF_ROLES }) {
            throw ForbiddenException("protection status requires a staff role")
        }
        val id = requireNotNull(partyId) { "path parameter 'partyId' is required" }
        return service.forParty(id).let { it.toResponse().copy(withdrawalPending = it.withdrawalPending) }
    }

    private companion object {
        const val CUSTOMER_EDGE_CLIENT = "openbank-edge"
        val STAFF_ROLES = setOf(
            Roles.OPERATOR,
            Roles.SUPERVISOR,
            ProtectedAccountResource.LEGAL_INTAKE,
            ProtectedAccountResource.LEGAL_OFFICER,
            ProtectedAccountResource.LEGAL_APPROVER,
            ProtectedAccountResource.LEGAL_COUNSEL,
            Roles.COMPLIANCE,
            Roles.AUDITOR,
        )
    }
}
