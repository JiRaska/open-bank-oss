// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.party.application.port.`in`.PartyUseCase
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartyType
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/**
 * The payer's name for a payment that a third party initiates (#15016). A payment order has to name its
 * payer, and psd2-service needs nothing else about the party, so it gets this instead of the party record.
 */
@Path("/api/v1/parties/{id}/payer-name")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Parties")
class PartyPayerNameResource(private val parties: PartyUseCase, private val identity: SecurityIdentity) {

    @GET
    @RolesAllowed("ROLE_API")
    @Authorize(action = "party.payer-name.disclose", resource = "#id")
    @Operation(summary = "Legal name of an active individual, for a payment order (psd2-service only)")
    suspend fun payerName(@PathParam("id") id: UUID): PayerNameResponse {
        // ROLE_API is held by every service account; the policy pins the same caller.
        if (!ServiceAccountIdentity.isPrincipal(identity, PSD2_PRINCIPAL)) {
            throw ForbiddenException("Caller is not permitted")
        }
        val party = parties.getParty(id)
        // Suspended, closed, merged and unverified parties do not start payments. Nor does anyone but an
        // individual: a business may need several signatures (ADR-0312), which one PSU's approval is not.
        if (party.status != PartyStatus.ACTIVE || party.partyType != PartyType.INDIVIDUAL) {
            throw NotFoundException("Party not found: $id")
        }
        return PayerNameResponse(party.legalName)
    }

    private companion object {
        const val PSD2_PRINCIPAL = "service-account-openbank-psd2"
    }
}

data class PayerNameResponse(val legalName: String)
