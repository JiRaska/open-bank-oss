// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import com.openbank.productcatalog.application.BacktestCommand
import com.openbank.productcatalog.application.RevisionBacktestService
import com.openbank.productcatalog.infrastructure.catalog.CatalogSchemaProfile
import com.openbank.productcatalog.infrastructure.security.CatalogRoles
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/** Wire shape of `BacktestRequest` (openapi.yaml). Every member nullable: absence is a 400, never a 500. */
data class BacktestRequest(
    val portfolio: JsonNode? = null,
    val from: String? = null,
    val to: String? = null,
    val baselineRevisionId: UUID? = null,
    val materialityThreshold: String? = null,
)

/**
 * ADR-0352 §11.4 repricing backtest: the behavioural diff of a candidate revision against the
 * published one, over a recorded portfolio the caller supplies. Maker-side and read-only, so it is
 * the authoring action `catalog.author` (staff only in the OPA bundle; never a machine identity).
 */
@ApplicationScoped
@Path("/api/v2/offerings/{offeringId}/revisions/{revisionId}/backtest")
class RevisionBacktestResource(
    private val service: RevisionBacktestService,
    private val schemaProfile: CatalogSchemaProfile,
) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, CatalogRoles.AUTHOR)
    @Authorize(action = "catalog.author", resource = "#offeringId")
    suspend fun backtest(
        @PathParam("offeringId") offeringId: UUID,
        @PathParam("revisionId") revisionId: UUID,
        request: BacktestRequest?,
    ): Response {
        val body = requireNotNull(request) { "request body is required" }
        val portfolio = requireNotNull(body.portfolio) { "portfolio is required" }
        require(portfolio.isObject) { "portfolio must be a JSON object" }
        require(portfolio.toString().length <= MAX_PORTFOLIO_CHARS) {
            "portfolio exceeds $MAX_PORTFOLIO_CHARS characters"
        }
        schemaProfile.requireValidInstance(portfolio)
        val command = BacktestCommand(
            offeringId = offeringId,
            revisionId = revisionId,
            baselineRevisionId = body.baselineRevisionId,
            from = date(body.from, "from"),
            to = date(body.to, "to"),
            materialityThreshold = body.materialityThreshold?.let(::threshold),
            portfolioJson = portfolio.toString(),
        )
        return Response.ok(service.backtest(command), MediaType.APPLICATION_JSON).build()
    }

    private fun date(value: String?, name: String): LocalDate {
        val text = requireNotNull(value) { "$name is required" }
        return try {
            LocalDate.parse(text)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("$name must be an ISO date (yyyy-MM-dd)", e)
        }
    }

    private fun threshold(text: String): BigDecimal {
        val value = text.toBigDecimalOrNull()
        require(value != null && value.signum() >= 0) { "materialityThreshold must be a non-negative decimal" }
        return value
    }

    companion object {
        /** Request budget on the document itself, before any parse of its accounts. */
        const val MAX_PORTFOLIO_CHARS: Int = 262_144
    }
}
