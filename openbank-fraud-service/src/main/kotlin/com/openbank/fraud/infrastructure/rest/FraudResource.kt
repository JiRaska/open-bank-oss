// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.rest

import com.openbank.fraud.application.port.`in`.ScoreFraudUseCase
import com.openbank.fraud.domain.mcp.McpShadowAssessment
import com.openbank.fraud.domain.model.FraudScore
import com.openbank.fraud.domain.model.FraudVerdict
import com.openbank.fraud.domain.model.ScoreRequest
import com.openbank.libs.authz.Authorize
import com.openbank.libs.fincrime.CounterpartyAccount
import com.openbank.libs.fincrime.CounterpartyScheme
import com.openbank.libs.fincrime.FraudRiskEvidence
import com.openbank.libs.fincrime.InitiationChannel
import com.openbank.libs.fincrime.InitiationMode
import com.openbank.libs.fincrime.InstructionOrigin
import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.libs.web.SyntheticTaintRelay
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.math.BigDecimal
import java.util.UUID

@Path("/api/v1/fraud")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Fraud")
class FraudResource {

    @Inject lateinit var scoreFraud: ScoreFraudUseCase

    @Inject lateinit var syntheticTaint: SyntheticTaintContext

    /**
     * Real-time scoring endpoint (ADR-0084 §1). Called — once wired — by the four payment surfaces
     * after SCA, alongside the ADR-0032 sanctions/AML gate. Phase 1 is inert: the stub rule set
     * always returns ALLOW and no surface calls this yet. Service-to-service + operator roles,
     * mirroring the other money-path services.
     */
    @POST
    @Path("/score")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "fraud.score")
    @SyntheticTaintRelay("openbank-delegation")
    @Operation(summary = "Score a payment intent and return a fraud verdict (ALLOW/CHALLENGE/REVIEW/DECLINE)")
    suspend fun score(req: ScoreFraudRequest): Response {
        req.validated()
        val result: FraudScore = scoreFraud.score(req.toDomain(syntheticTaint.tainted))
        return Response.ok(result.toResponse()).build()
    }

    @GET
    @Path("/review-queue")
    @RolesAllowed("ROLE_COMPLIANCE", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "fraud.review.read")
    @Operation(summary = "Analyst review queue: newest REVIEW verdicts (ADR-0230)")
    suspend fun reviewQueue(@QueryParam("limit") @DefaultValue("50") limit: Int): Response {
        val rows = scoreFraud.reviewQueue("REVIEW", limit)
        return Response.ok(rows).build()
    }

    @GET
    @Path("/mcp-proposals/shadow-summary")
    @RolesAllowed("ROLE_COMPLIANCE", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "fraud.review.read")
    @Operation(summary = "Aggregate MCP proposal shadow observations; synthetic traffic excluded")
    suspend fun mcpShadowSummary(@QueryParam("windowHours") @DefaultValue("24") windowHours: Int): Response =
        Response.ok(scoreFraud.mcpShadowSummary(windowHours)).build()
}

data class ScoreFraudRequest(
    val amount: BigDecimal,
    val currency: String,
    val rail: String,
    val accountId: UUID? = null,
    val counterpartyId: UUID? = null,
    // ADR-0377 D3, additive: the payee account, how the operation was initiated, and through
    // which channel. All optional on the wire so every existing caller (and pact) stays valid.
    val counterparty: CounterpartyWire? = null,
    val initiationMode: String? = null,
    val channel: String? = null,
    val origin: String? = null,
    val originClientId: String? = null,
    val proposalAgeSeconds: Long? = null,
)

/*
 * Reject a malformed scoring request at the HTTP boundary, as a 400.
 *
 * Nothing validated `currency` before this, and Jackson **coerces** a JSON scalar of the wrong type
 * into a `String` rather than rejecting it: `{"currency": false}` deserialises to the five-character
 * `"false"`. That reached `fraud_scores.currency`, a `varchar(3)`, and Postgres raised
 * `22001 value too long`, which surfaced as a Hibernate `DataException` and — with no mapper for it
 * — a **500** from `GenericExceptionMapper`. The 2026-08-03 `api-fuzz-authenticated` run
 * (30804842325, job 91657718387) reported it as this service's only `Server error`, on exactly that
 * body. A wrongly-typed field is a client error; reporting it as 5xx also charges a money-path
 * service's error budget for someone else's bad request.
 *
 * Deliberately `require` (-> `IllegalArgumentException` -> 400 via `openbank-libs-runtime`'s
 * `CommonExceptionMappers`) rather than a service-local `ExceptionMapper`: libs owns the mappers for
 * JDK types, and a second mapper for one type is picked non-deterministically per request.
 *
 * The bound is the *storage* contract, so it cannot silently drift back: `currency` must be exactly
 * the three upper-case letters ISO 4217 defines and the column holds.
 */

/** The payee account on the wire. Personal data: never logged; fraud-service keys it on arrival. */
data class CounterpartyWire(val scheme: String? = null, val value: String? = null) {
    override fun toString(): String = "CounterpartyWire(scheme=$scheme, value=<redacted>)"
}

internal fun ScoreFraudRequest.validated() {
    require(currency.matches(ISO_4217)) { "currency must be a 3-letter ISO 4217 code" }
    require(rail.isNotBlank()) { "rail is required" }
    counterparty?.let { cp ->
        require(CounterpartyScheme.entries.any { it.name == cp.scheme }) {
            "counterparty.scheme must be one of ${CounterpartyScheme.entries}"
        }
        val value = cp.value
        require(!value.isNullOrBlank() && value.length <= MAX_COUNTERPARTY_LENGTH) {
            "counterparty.value is required and at most $MAX_COUNTERPARTY_LENGTH characters"
        }
    }
    require(initiationMode == null || InitiationMode.entries.any { it.name == initiationMode }) {
        "initiationMode must be one of ${InitiationMode.entries}"
    }
    require(channel == null || InitiationChannel.entries.any { it.name == channel }) {
        "channel must be one of ${InitiationChannel.entries}"
    }
    require(origin == null || InstructionOrigin.entries.any { it.name == origin }) {
        "origin must be one of ${InstructionOrigin.entries}"
    }
    FraudRiskEvidence(
        channel = channel?.let(InitiationChannel::valueOf),
        origin = origin?.let(InstructionOrigin::valueOf),
        originClientId = originClientId,
        proposalAgeSeconds = proposalAgeSeconds,
    )
}

private val ISO_4217 = Regex("^[A-Z]{3}$")

private const val MAX_COUNTERPARTY_LENGTH = 64

data class ScoreFraudResponse(
    val verdict: String,
    val score: Int,
    val reasons: List<String>,
    val ruleVersion: String,
    val mcpShadow: McpShadowResponse? = null,
)

data class McpShadowResponse(val verdict: String, val score: Int, val reasons: List<String>, val modelVersion: String)

internal fun ScoreFraudRequest.toDomain(synthetic: Boolean) = ScoreRequest(
    amount = amount,
    currency = currency,
    rail = rail,
    accountId = accountId,
    counterpartyId = counterpartyId,
    counterparty = counterparty?.let { cp ->
        CounterpartyAccount.of(CounterpartyScheme.valueOf(cp.scheme.orEmpty()), cp.value.orEmpty())
    },
    initiationMode = initiationMode?.let(InitiationMode::valueOf),
    channel = channel?.let(InitiationChannel::valueOf),
    evidence = FraudRiskEvidence(
        channel = channel?.let(InitiationChannel::valueOf),
        origin = origin?.let(InstructionOrigin::valueOf),
        originClientId = originClientId,
        proposalAgeSeconds = proposalAgeSeconds,
    ),
    synthetic = synthetic,
)

internal fun FraudScore.toResponse(): ScoreFraudResponse {
    // UNKNOWN is a consumer's reading of an unreadable answer (ADR-0353 D4); emitting it would hand
    // every rail a verdict this service never rendered. Fail closed: a 500, never a fake verdict.
    check(verdict != FraudVerdict.UNKNOWN) { "fraud-service must never emit the consumer-only UNKNOWN verdict" }
    return ScoreFraudResponse(
        verdict = verdict.name,
        score = score,
        reasons = reasons,
        ruleVersion = ruleVersion,
        mcpShadow = mcpShadow?.toResponse(),
    )
}

private fun McpShadowAssessment.toResponse() = McpShadowResponse(
    verdict = verdict.name,
    score = score,
    reasons = reasons.map { it.name },
    modelVersion = modelVersion,
)
