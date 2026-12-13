// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.productcatalog.application.BacktestBusyException
import com.openbank.productcatalog.application.CatalogForbiddenException
import com.openbank.productcatalog.application.ExplainCommand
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
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/**
 * ADR-0352 phase 5 per-rule explain: why did this revision emit these postings, rejections and
 * schedules for this account? Replays one account of a recorded history under the revision and
 * answers the canonical `openbank.product-explain.v1` trace (instruction, `ruleId`, IR pointer).
 *
 * Same gate as the backtest — `catalog.author`, verified human staff only — because it exposes the
 * behaviour of an unpublished draft, and the same strict body handling: unknown members are refused.
 */
@ApplicationScoped
@Path("/api/v2/offerings/{offeringId}/revisions/{revisionId}/explain")
class RevisionExplainResource(
    private val service: RevisionBacktestService,
    private val schemaProfile: CatalogSchemaProfile,
    private val identity: SecurityIdentity,
) {
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN, CatalogRoles.AUTHOR)
    @Authorize(action = "catalog.author", resource = "#offeringId")
    suspend fun explain(
        @PathParam("offeringId") offeringId: UUID,
        @PathParam("revisionId") revisionId: UUID,
        request: JsonNode?,
    ): Response {
        if (!ServiceAccountIdentity.isHumanStaff(identity)) {
            throw CatalogForbiddenException("explain requires a verified human staff member")
        }
        return Response.ok(service.explain(command(offeringId, revisionId, request)), MediaType.APPLICATION_JSON)
            .build()
    }

    @ServerExceptionMapper
    fun busy(e: BacktestBusyException): Response = Response.status(TOO_MANY_REQUESTS)
        .header("Retry-After", RETRY_AFTER_SECONDS)
        .type(MediaType.APPLICATION_JSON)
        .entity(mapOf("error" to "TOO_MANY_REQUESTS", "message" to (e.message ?: "busy")))
        .build()

    private fun command(offeringId: UUID, revisionId: UUID, request: JsonNode?): ExplainCommand {
        val body = requireNotNull(request) { "request body is required" }
        require(body.isObject) { "request body must be a JSON object" }
        val unknown = body.fieldNames().asSequence().filterNot { it in MEMBERS }.toList()
        require(unknown.isEmpty()) { "unknown request member(s) $unknown; allowed ${MEMBERS.sorted()}" }
        val portfolio = requireNotNull(body.get("portfolio")?.takeUnless { it.isNull }) { "portfolio is required" }
        require(portfolio.isObject) { "portfolio must be a JSON object" }
        val text = portfolio.toString()
        require(text.length <= RevisionBacktestResource.MAX_PORTFOLIO_CHARS) {
            "portfolio exceeds ${RevisionBacktestResource.MAX_PORTFOLIO_CHARS} characters"
        }
        schemaProfile.requireValidInstance(portfolio)
        val accountId = requireNotNull(text(body, "accountId")) { "accountId is required" }
        require(accountId.isNotBlank()) { "accountId must not be blank" }
        return ExplainCommand(
            offeringId = offeringId,
            revisionId = revisionId,
            accountId = accountId,
            from = date(text(body, "from"), "from"),
            to = date(text(body, "to"), "to"),
            portfolioJson = text,
        )
    }

    private fun text(body: JsonNode, name: String): String? {
        val node = body.get(name)?.takeUnless { it.isNull } ?: return null
        require(node.isTextual) { "$name must be a string" }
        return node.asText()
    }

    private fun date(value: String?, name: String): LocalDate {
        val text = requireNotNull(value) { "$name is required" }
        return try {
            LocalDate.parse(text)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("$name must be an ISO date (yyyy-MM-dd)", e)
        }
    }

    companion object {
        private const val TOO_MANY_REQUESTS = 429
        private const val RETRY_AFTER_SECONDS = "5"
        private val MEMBERS = setOf("portfolio", "from", "to", "accountId")
    }
}
