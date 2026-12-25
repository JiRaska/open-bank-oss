// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import com.openbank.lending.application.port.`in`.PartyOpenCreditUseCase
import com.openbank.lending.application.port.`in`.ServicingUseCase
import com.openbank.libs.authz.Authorize
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/**
 * Whether any loan of this party is past due on the bank accounting day (#19255).
 *
 * Engagement clears the marketing `ARREARS` exclusion only when this read succeeds and answers
 * false. A caller that cannot reach the route must keep the exclusion: not knowing is not a cure.
 * The body is one boolean. Loan ids and amounts stay inside lending.
 */
@Path("/api/v1/lending/parties")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Loan origination, servicing, collateral and IFRS 9 provisioning")
@RolesAllowed("ROLE_API")
class PartyArrearsResource(
    private val servicing: ServicingUseCase,
    private val openCredit: PartyOpenCreditUseCase,
) {

    @GET
    @Path("/{partyId}/arrears")
    @Authorize(action = "lending.arrears.read", resource = "")
    @Operation(summary = "Whether any open loan of this party is past due on the bank accounting day")
    fun arrears(@PathParam("partyId") partyId: UUID): Uni<Map<String, Boolean>> =
        servicing.partyHasOverdueLoan(partyId).map { overdue -> mapOf("overdue" to overdue) }

    /**
     * Party-service asks this before a GDPR Art. 17 erasure (#15755) and refuses when it gets no answer.
     * One boolean, for the same reason as [arrears].
     */
    @GET
    @Path("/{partyId}/open-credit")
    @Authorize(action = "lending.openCredit.read", resource = "")
    @Operation(summary = "Whether this party has a loan, a loan application or a decline review that is not finished")
    fun openCredit(@PathParam("partyId") partyId: UUID): Uni<Map<String, Boolean>> =
        openCredit.partyHasOpenCredit(partyId).map { open -> mapOf("open" to open) }
}
