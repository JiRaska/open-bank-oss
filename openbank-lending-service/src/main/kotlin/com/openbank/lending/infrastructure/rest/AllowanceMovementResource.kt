// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import com.openbank.lending.application.port.`in`.AllowanceMovementUseCase
import com.openbank.lending.domain.model.AllowanceMovementReport
import com.openbank.libs.authz.Authorize
import io.smallrye.mutiny.Uni
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * The recorded movements of the loss allowance for supervisory reporting (FINREP F 12.01 and F 12.02,
 * #9889). One `GET`, aggregates only: no loan id, party id or contract number leaves here.
 *
 * It shares the action of [ExposureQualityResource] on purpose: the same readers, for the same report
 * set, over the same provisioning records.
 */
@Path("/api/v1/lending/reporting/allowance-movements")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Loan origination, servicing, collateral and IFRS 9 provisioning")
@RolesAllowed("ROLE_API", "ROLE_CREDIT_RISK", "ROLE_ADMIN")
class AllowanceMovementResource(private val allowances: AllowanceMovementUseCase) {

    @GET
    @Operation(
        summary = "Recorded movements of the loss allowance over a period, by stage, aggregated",
        description = "Read from the provisioning records and the releases recorded when loans left the book; " +
            "nothing is assessed on read. What the records cannot tell apart is counted.",
    )
    @Authorize(action = "lending.exposureQuality.read", resource = "")
    fun allowanceMovements(
        @QueryParam("from") from: String?,
        @QueryParam("to") to: String?,
    ): Uni<AllowanceMovementReport> = allowances.allowanceMovements(isoDate("from", from), isoDate("to", to))

    private fun isoDate(name: String, value: String?): LocalDate = try {
        LocalDate.parse(requireNotNull(value) { "query parameter '$name' is required" })
    } catch (e: DateTimeParseException) {
        throw IllegalArgumentException("query parameter '$name' must be an ISO date (yyyy-MM-dd)", e)
    }
}
