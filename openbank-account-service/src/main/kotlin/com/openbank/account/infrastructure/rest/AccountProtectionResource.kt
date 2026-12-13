// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.usecase.ProtectedAccountStatusService
import com.openbank.account.application.usecase.ProtectionStatus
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
import java.time.LocalDate
import java.util.UUID

/**
 * Protection status (o.s.ř. §304c) of one account — the "Chráněný účet" badge. Action
 * `account.protected.status` is deliberately NOT named `*.read`/`*.list`: base rest.rego grants
 * every `*.read` to any operator/admin, and ADR-0397 D5 keeps admin and viewer out of the legal
 * surface. Human staff only; the status carries no debtor name and no court-notice detail.
 */
@Path("/api/v1/accounts/{accountId}/protection")
@Produces(MediaType.APPLICATION_JSON)
class AccountProtectionResource(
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
    @Authorize(action = "account.protected.status", resource = "#accountId")
    @Operation(summary = "Protected-account status of one account")
    suspend fun get(@PathParam("accountId") accountId: UUID?): ProtectionStatusResponse {
        identity.requireHumanStaff()
        val id = requireNotNull(accountId) { "path parameter 'accountId' is required" }
        return service.forAccount(id).toResponse()
    }
}

/** The same status for a party (Customer 360). Lives under the account-service route prefix. */
@Path("/api/v1/accounts/parties/{partyId}/protection")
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
    @Authorize(action = "account.protected.status", resource = "#partyId")
    @Operation(summary = "Protected-account status of one party")
    suspend fun get(@PathParam("partyId") partyId: UUID?): ProtectionStatusResponse {
        identity.requireHumanStaff()
        val id = requireNotNull(partyId) { "path parameter 'partyId' is required" }
        return service.forParty(id).toResponse()
    }
}

// Both reads: front-line (operator, supervisor) plus the four legal roles, compliance and audit.
// No admin, no viewer (ADR-0397 D5). Kept identical to account_rest_ext.rego `account.protected.status`.

internal fun SecurityIdentity.requireHumanStaff(): String {
    if (!ServiceAccountIdentity.isHumanStaff(this)) {
        throw ForbiddenException("protected-account actions require an interactive staff identity")
    }
    return principal.name
}

data class ProtectionStatusResponse(
    val protected: Boolean,
    val requestId: UUID?,
    val status: String?,
    val designatedAccountId: UUID?,
    val designatedAt: LocalDate?,
)

private fun ProtectionStatus.toResponse() =
    ProtectionStatusResponse(protected, requestId, status?.name, designatedAccountId, designatedAt)
