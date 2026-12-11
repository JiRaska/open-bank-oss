// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.productcatalog.application.BacktestBusyException
import com.openbank.productcatalog.application.BacktestCommand
import com.openbank.productcatalog.application.CatalogForbiddenException
import com.openbank.productcatalog.application.RevisionBacktestService
import com.openbank.productcatalog.infrastructure.catalog.CatalogSchemaProfile
import com.openbank.productcatalog.infrastructure.security.CatalogRoles
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.jboss.resteasy.reactive.server.ServerExceptionMapper
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * ADR-0352 §11.4 repricing backtest: the behavioural diff of a candidate revision against the
 * currently effective published one, over a recorded portfolio the caller supplies.
 *
 * Gated as the authoring action `catalog.author`, not `catalog.read`: the diff exposes the behaviour of
 * an unpublished draft. Staff only — OPA grants the action to no machine identity, and because
 * `@Authorize` is advisory while AUTHZ_ENFORCE=false, the human-staff check is also enforced here
 * (the same positive-evidence test `publish-ir` uses).
 *
 * The body is read as a tree and its members checked explicitly: the service's mapper ignores unknown
 * properties, and a misspelt `baselineRevisionId` silently falling back to the default baseline would
 * answer a different question than the one asked.
 */
@ApplicationScoped
@Path("/api/v2/offerings/{offeringId}/revisions/{revisionId}/backtest")
class RevisionBacktestResource(
    private val service: RevisionBacktestService,
    private val schemaProfile: CatalogSchemaProfile,
    private val identity: SecurityIdentity,
) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, CatalogRoles.AUTHOR)
    @Authorize(action = "catalog.author", resource = "#offeringId")
    suspend fun backtest(
        @PathParam("offeringId") offeringId: UUID,
        @PathParam("revisionId") revisionId: UUID,
        request: JsonNode?,
    ): Response {
        if (!ServiceAccountIdentity.isHumanStaff(identity)) {
            throw CatalogForbiddenException("backtest requires a verified human staff member")
        }
        val command = command(offeringId, revisionId, request)
        return Response.ok(service.backtest(command), MediaType.APPLICATION_JSON).build()
    }

    /** Capacity exhausted: the fleet's limiter shape (libs-runtime `RateLimitFilter`), 429 + Retry-After. */
    @ServerExceptionMapper
    fun busy(e: BacktestBusyException): Response = Response.status(TOO_MANY_REQUESTS)
        .header("Retry-After", RETRY_AFTER_SECONDS)
        .type(MediaType.APPLICATION_JSON)
        .entity(mapOf("error" to "TOO_MANY_REQUESTS", "message" to (e.message ?: "busy")))
        .build()

    private fun command(offeringId: UUID, revisionId: UUID, request: JsonNode?): BacktestCommand {
        val body = requireNotNull(request) { "request body is required" }
        require(body.isObject) { "request body must be a JSON object" }
        val unknown = body.fieldNames().asSequence().filterNot { it in MEMBERS }.toList()
        require(unknown.isEmpty()) { "unknown request member(s) $unknown; allowed ${MEMBERS.sorted()}" }
        val portfolio = requireNotNull(body.get("portfolio")?.takeUnless { it.isNull }) { "portfolio is required" }
        require(portfolio.isObject) { "portfolio must be a JSON object" }
        val text = portfolio.toString()
        require(text.length <= MAX_PORTFOLIO_CHARS) { "portfolio exceeds $MAX_PORTFOLIO_CHARS characters" }
        schemaProfile.requireValidInstance(portfolio)
        return BacktestCommand(
            offeringId = offeringId,
            revisionId = revisionId,
            baselineRevisionId = text(body, "baselineRevisionId")?.let(::uuid),
            from = date(text(body, "from"), "from"),
            to = date(text(body, "to"), "to"),
            materialityThreshold = text(body, "materialityThreshold")?.let(::threshold),
            portfolioJson = text,
        )
    }

    private fun text(body: JsonNode, name: String): String? {
        val node = body.get(name)?.takeUnless { it.isNull } ?: return null
        require(node.isTextual) { "$name must be a string" }
        return node.asText()
    }

    private fun uuid(text: String): UUID = try {
        UUID.fromString(text)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("baselineRevisionId must be a UUID", e)
    }

    private fun date(value: String?, name: String): LocalDate {
        val text = requireNotNull(value) { "$name is required" }
        return try {
            LocalDate.parse(text)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("$name must be an ISO date (yyyy-MM-dd)", e)
        }
    }

    /** The openapi pattern, enforced here: no sign, no exponent, no leading dot. */
    private fun threshold(text: String): BigDecimal {
        require(THRESHOLD.matches(text)) { "materialityThreshold must match ${THRESHOLD.pattern}" }
        return BigDecimal(text)
    }

    companion object {
        /** Request budget on the document itself, before any parse of its accounts. */
        const val MAX_PORTFOLIO_CHARS: Int = 262_144
        private const val TOO_MANY_REQUESTS = 429
        private const val RETRY_AFTER_SECONDS = "5"
        private val MEMBERS = setOf("portfolio", "from", "to", "baselineRevisionId", "materialityThreshold")
        private val THRESHOLD = Regex("^[0-9]+(\\.[0-9]+)?$")
    }
}
