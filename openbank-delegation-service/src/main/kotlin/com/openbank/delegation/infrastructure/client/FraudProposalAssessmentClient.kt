// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.delegation.application.port.out.ProposalFraudAssessment
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentRequest
import com.openbank.delegation.application.port.out.ProposalFraudMetrics
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * fraud-service `POST /api/v1/fraud/score/mcp-proposal` (ADR-0384 D5), action `fraud.score`.
 * Default oidc-client (`openbank-services`): that is the identity `fraud_rest_ext.rego`'s
 * `service-fraud-scoring` reason admits, so no policy change is needed. No retry and no circuit
 * breaker here on purpose: the approval waits for this call, and [com.openbank.delegation.application.usecase.ProposalFraudGate]
 * bounds it with one timeout and turns every failure into `verdict_unavailable`.
 */
@OidcClientFilter
@RegisterRestClient(configKey = "fraud-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@Path("/api/v1/fraud")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface FraudServiceRestClient {
    @POST
    @Path("/score/mcp-proposal")
    suspend fun assessMcpProposal(request: FraudMcpProposalWire): FraudMcpProposalAnswer
}

data class FraudMcpProposalWire(
    val proposalId: UUID,
    val partyId: UUID,
    val debtorAccountId: UUID,
    val mcpClientId: String,
    val amount: BigDecimal,
    val currency: String,
    val counterparty: FraudCounterpartyWire?,
    val connectedAt: Instant,
    val proposedAt: Instant,
    val keyNovel: Boolean,
    val synthetic: Boolean,
) {
    override fun toString(): String = "FraudMcpProposalWire(proposalId=$proposalId, counterparty=<redacted>)"
}

data class FraudCounterpartyWire(val scheme: String, val value: String) {
    override fun toString(): String = "FraudCounterpartyWire(scheme=$scheme, value=<redacted>)"
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class FraudMcpProposalAnswer(
    val verdict: String? = null,
    val modelVersion: String? = null,
    val reasons: List<String>? = null,
)

@ApplicationScoped
class FraudProposalAssessmentClient @Inject constructor(@RestClient private val client: FraudServiceRestClient) :
    ProposalFraudAssessmentPort {

    override suspend fun assess(request: ProposalFraudAssessmentRequest): ProposalFraudAssessment {
        val answer = client.assessMcpProposal(
            FraudMcpProposalWire(
                proposalId = request.proposalId,
                partyId = request.partyId,
                debtorAccountId = request.debtorAccountId,
                mcpClientId = request.mcpClientId,
                amount = request.amount,
                currency = request.currency,
                counterparty = request.creditorIban?.let { FraudCounterpartyWire("IBAN", it) },
                connectedAt = request.connectedAt,
                proposedAt = request.proposedAt,
                keyNovel = request.keyNovel,
                synthetic = request.synthetic,
            ),
        )
        // A missing field is MALFORMED_RESPONSE at the gate (the empty verdict is not in its set).
        return ProposalFraudAssessment(
            answer.verdict.orEmpty(),
            answer.modelVersion.orEmpty(),
            answer.reasons.orEmpty(),
        )
    }
}

/** `openbank_delegation_proposal_fraud_evidence_total{mode,outcome}`; both labels are closed sets. */
@ApplicationScoped
class MicrometerProposalFraudMetrics @Inject constructor(private val registry: MeterRegistry) : ProposalFraudMetrics {
    override fun record(mode: String, outcome: String) {
        Counter.builder("openbank.delegation.proposal.fraud.evidence")
            .description("Fraud evidence obtained when a customer approves an MCP proposal (ADR-0384 D5)")
            .tag("mode", mode)
            .tag("outcome", outcome)
            .register(registry)
            .increment()
    }
}
