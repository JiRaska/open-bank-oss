// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.web.ApprovalEndpointSupport
import com.openbank.libs.approval.web.DecideApprovalRequest
import com.openbank.libs.authz.Authorize
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag

/**
 * The second person's side of [PartyStaffExportResource]. Separate from [ApprovalResource], whose
 * operators neither see nor decide these requests. The requester is refused by the store, by account
 * and by verified person; a machine identity or a token without a verified person is refused before it. The
 * actions end in neither ".read" nor ".list": the shared policy opens those verbs to operators.
 */
@Path("/api/v1/parties/full-record-approvals")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Party Approvals", description = "Four-eyes decisions for gated party actions")
class PartyFullExportApprovalResource(approvalStore: ApprovalStore) {

    @Inject
    lateinit var identity: SecurityIdentity

    // The person and the deciding roles are stored with the decision; the export checks both when it is used.
    private val support = ApprovalEndpointSupport(
        ApprovalQueue(approvalStore, { DECIDING_ROLES.filter(identity::hasRole).toSet() }) { it.isFullExport() },
    )

    @GET
    @RolesAllowed("ROLE_ADMIN", "ROLE_DPO")
    @Authorize(action = "party.gdprExport.approval.inspect", resource = "")
    @Operation(summary = "List open requests for the complete record of a party, oldest first")
    suspend fun listPending(@QueryParam("limit") @DefaultValue("50") limit: Int): Response {
        identity.requireInteractiveStaff()
        return support.listPending(limit)
    }

    @PATCH
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed("ROLE_ADMIN", "ROLE_DPO")
    @Authorize(action = "party.gdprExport.approval.decide", resource = "#id")
    @Operation(summary = "Approve or reject a request for the complete record of a party")
    suspend fun decide(@PathParam("id") id: String, request: DecideApprovalRequest?): Response =
        support.decide(id, request) {
            identity.also {
                it.requireInteractiveStaff()
                it.requirePerson()
            }
        }

    companion object {
        /** The roles of [decide]'s `@RolesAllowed`. */
        val DECIDING_ROLES = setOf("ROLE_ADMIN", "ROLE_DPO")
    }
}

internal fun PendingApproval.isFullExport() = action == PartyStaffExportResource.ACTION
