// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import com.openbank.lending.application.port.`in`.ExposureQualityUseCase
import com.openbank.lending.domain.model.ExposureQualityReport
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
 * The recorded credit quality of the loan book for supervisory reporting (FINREP F 18.00 and
 * F 19.00, #9888). One `GET`, aggregates only: no loan id, party id or contract number leaves here.
 *
 * `ROLE_API` is admitted because the caller is finrep-service; OPA's `lending.exposureQuality.read`
 * narrows it to that one service account (`lending_rest_ext.rego`).
 */
@Path("/api/v1/lending/reporting/exposure-quality")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Lending", description = "Loan origination, servicing, collateral and IFRS 9 provisioning")
@RolesAllowed("ROLE_API", "ROLE_CREDIT_RISK", "ROLE_ADMIN")
class ExposureQualityResource(private val exposures: ExposureQualityUseCase) {

    @GET
    @Operation(
        summary = "Recorded stage, days past due, forbearance and credit loss of the book on a date, aggregated",
        description = "Read from that day's provisioning records and granted forbearance measures; nothing is " +
            "assessed on read. Loans the day's cycle did not cover are counted in unassessedLoans.",
    )
    @Authorize(action = "lending.exposureQuality.read", resource = "")
    fun exposureQuality(@QueryParam("asOf") asOf: String?): Uni<ExposureQualityReport> {
        val date = try {
            LocalDate.parse(requireNotNull(asOf) { "query parameter 'asOf' is required" })
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("query parameter 'asOf' must be an ISO date (yyyy-MM-dd)", e)
        }
        return exposures.exposureQuality(date)
    }
}
