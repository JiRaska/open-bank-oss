// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.rest

import com.openbank.fraud.application.port.out.McpShadowSummary
import com.openbank.fraud.application.port.out.RecordedMcpShadowVerdict
import com.openbank.fraud.application.usecase.McpProposalAssessmentCommand
import com.openbank.fraud.application.usecase.McpProposalShadowService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.fincrime.CounterpartyAccount
import com.openbank.libs.fincrime.CounterpartyScheme
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * ADR-0384 D5, shadow mode. delegation-service calls [assess] when a customer approves an MCP
 * proposal; the answer is evidence on the approval record, never a gate. Same `fraud.score`
 * action as `/score` (it scores a value movement, ADR-0377 D1), so the existing narrow M2M grant
 * and the edge veto in `fraud_rest_ext.rego` apply unchanged.
 */
@Path("/api/v1/fraud")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Fraud")
class FraudMcpProposalResource {

    @Inject lateinit var shadow: McpProposalShadowService

    @POST
    @Path("/score/mcp-proposal")
    @RolesAllowed("ROLE_API", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "fraud.score")
    @Operation(summary = "Shadow-score a customer-approved MCP proposal (ADR-0384 D5); idempotent per proposal id")
    suspend fun assess(request: McpProposalAssessmentRequest?): McpProposalAssessmentResponse {
        requireNotNull(request) { "request body is required" }
        return McpProposalAssessmentResponse.from(shadow.assess(request.toCommand()))
    }

    /** Stream G2 operator panel: bounded distribution only, synthetic excluded. Staff-only (machines vetoed in rego). */
    @GET
    @Path("/mcp-proposals/shadow-summary")
    @RolesAllowed("ROLE_COMPLIANCE", "ROLE_OPERATOR", "ROLE_ADMIN")
    @Authorize(action = "fraud.review.read")
    @Operation(summary = "Distribution of MCP shadow verdicts and reason codes over a window (default 24h)")
    suspend fun summary(@QueryParam("windowHours") windowHours: Int?): McpShadowSummary {
        val hours = windowHours ?: DEFAULT_WINDOW_HOURS
        require(hours in 1..MAX_WINDOW_HOURS) { "windowHours must be within 1..$MAX_WINDOW_HOURS" }
        return shadow.summary(Duration.ofHours(hours.toLong()))
    }

    private companion object {
        const val DEFAULT_WINDOW_HOURS = 24
        const val MAX_WINDOW_HOURS = 24 * 90
    }
}

data class McpProposalAssessmentRequest(
    val proposalId: UUID? = null,
    val partyId: UUID? = null,
    val debtorAccountId: UUID? = null,
    val mcpClientId: String? = null,
    val amount: BigDecimal? = null,
    val currency: String? = null,
    val counterparty: CounterpartyWire? = null,
    val connectedAt: Instant? = null,
    val proposedAt: Instant? = null,
    val keyNovel: Boolean? = null,
    val synthetic: Boolean? = null,
) {
    fun toCommand(): McpProposalAssessmentCommand {
        val amt = requireNotNull(amount) { "amount is required" }
        require(amt.signum() > 0) { "amount must be positive" }
        val ccy = requireNotNull(currency) { "currency is required" }
        require(ccy.matches(Regex("^[A-Z]{3}$"))) { "currency must be a 3-letter ISO 4217 code" }
        val client = requireNotNull(mcpClientId) { "mcpClientId is required" }
        require(client.isNotBlank() && client.length <= MAX_CLIENT_ID) { "mcpClientId must be 1..$MAX_CLIENT_ID chars" }
        val cp = counterparty?.let {
            require(CounterpartyScheme.entries.any { s -> s.name == it.scheme }) { "counterparty.scheme is invalid" }
            require(!it.value.isNullOrBlank() && it.value.length <= CounterpartyAccount.MAX_LENGTH) {
                "counterparty.value is required and bounded"
            }
            CounterpartyAccount.of(CounterpartyScheme.valueOf(it.scheme.orEmpty()), it.value)
        }
        return McpProposalAssessmentCommand(
            proposalId = requireNotNull(proposalId) { "proposalId is required" },
            partyId = requireNotNull(partyId) { "partyId is required" },
            debtorAccountId = requireNotNull(debtorAccountId) { "debtorAccountId is required" },
            mcpClientId = client,
            amount = amt,
            currency = ccy,
            counterparty = cp,
            connectedAt = requireNotNull(connectedAt) { "connectedAt is required" },
            proposedAt = requireNotNull(proposedAt) { "proposedAt is required" },
            keyNovel = keyNovel ?: false,
            synthetic = synthetic ?: false,
        )
    }

    override fun toString(): String = "McpProposalAssessmentRequest(proposalId=$proposalId, counterparty=<redacted>)"

    private companion object {
        const val MAX_CLIENT_ID = 128
    }
}

data class McpProposalAssessmentResponse(
    val proposalId: UUID,
    /** Always SHADOW today: the verdict is evidence, no surface honours it. */
    val mode: String,
    val verdict: String,
    val score: Int,
    val reasons: List<String>,
    val amountBand: String,
    val modelVersion: String,
    val assessedAt: Instant,
) {
    companion object {
        fun from(r: RecordedMcpShadowVerdict) = McpProposalAssessmentResponse(
            proposalId = r.proposalId,
            mode = "SHADOW",
            verdict = r.assessment.verdict.name,
            score = r.assessment.score,
            reasons = r.assessment.reasons.map { it.name }.sorted(),
            amountBand = r.assessment.amountBand.name,
            modelVersion = r.assessment.modelVersion,
            assessedAt = r.assessedAt,
        )
    }
}
