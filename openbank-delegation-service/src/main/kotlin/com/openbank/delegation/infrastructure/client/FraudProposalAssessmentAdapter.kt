// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.domain.model.OwnAccountTransferProposalPayload
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

@Path("/api/v1/fraud")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@OidcClientFilter("m2m")
@RegisterRestClient(configKey = "fraud-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
interface FraudServiceRestClient {
    @POST
    @Path("/score")
    suspend fun score(request: FraudScoreClientRequest): FraudScoreClientResponse
}

data class FraudScoreClientRequest(
    val amount: BigDecimal,
    val currency: String,
    val rail: String,
    val accountId: UUID,
    val counterpartyId: UUID? = null,
    val counterparty: FraudCounterpartyClientRequest? = null,
    val initiationMode: String,
    val channel: String,
    val origin: String,
    val originClientId: String,
    val proposalAgeSeconds: Long,
)

data class FraudCounterpartyClientRequest(val scheme: String, val value: String) {
    override fun toString(): String = "FraudCounterpartyClientRequest(scheme=$scheme, value=<redacted>)"
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class FraudScoreClientResponse(
    val verdict: String,
    val score: Int,
    val reasons: List<String>,
    val ruleVersion: String,
    val mcpShadow: FraudMcpShadowClientResponse? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FraudMcpShadowClientResponse(
    val verdict: String,
    val score: Int,
    val reasons: List<String>,
    val modelVersion: String,
)

@ApplicationScoped
class FraudProposalAssessmentAdapter @Inject constructor(
    @RestClient private val client: FraudServiceRestClient,
    @ConfigProperty(name = "openbank.delegation.fraud-assessment.timeout", defaultValue = "PT2S")
    private val timeout: Duration,
) : ProposalFraudAssessmentPort {

    // A REST client exposes transport, HTTP-mapping and codec failures through unrelated Exception
    // subtypes. Cancellation is rethrown separately; every other failure is explicit unavailable evidence.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun assess(proposal: PaymentProposal, now: OffsetDateTime): ProposalFraudEvidence {
        val response = try {
            withTimeout(timeout.toMillis()) { client.score(proposal.toFraudRequest(now)) }
        } catch (_: TimeoutCancellationException) {
            return unavailable(ProposalFraudEvidence.UnavailableCause.TIMEOUT)
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            return unavailable(ProposalFraudEvidence.UnavailableCause.ERROR)
        }
        return try {
            val shadow = response.mcpShadow ?: throw IllegalArgumentException("missing MCP shadow observation")
            ProposalFraudEvidence.Assessed(
                verdict = FraudVerdict.valueOf(response.verdict),
                ruleVersion = response.ruleVersion,
                shadowVerdict = FraudVerdict.valueOf(shadow.verdict),
                shadowScore = shadow.score,
                shadowReasons = shadow.reasons,
                shadowModelVersion = shadow.modelVersion,
            )
        } catch (_: IllegalArgumentException) {
            unavailable(ProposalFraudEvidence.UnavailableCause.MALFORMED_RESPONSE)
        }
    }

    private fun unavailable(cause: ProposalFraudEvidence.UnavailableCause) = ProposalFraudEvidence.Unavailable(cause)
}

private fun PaymentProposal.toFraudRequest(now: OffsetDateTime): FraudScoreClientRequest {
    val payment = payload as? PaymentProposalPayload
    val ownAccount = payload as? OwnAccountTransferProposalPayload
    return FraudScoreClientRequest(
        amount = payload.amount,
        currency = payload.currency,
        rail = when (payload.operationType) {
            PaymentProposalOperationType.SEPA_PAYMENT -> "SEPA"
            PaymentProposalOperationType.DOMESTIC_PAYMENT -> "DOMESTIC"
            PaymentProposalOperationType.OWN_ACCOUNT_TRANSFER -> "OWN_ACCOUNT"
        },
        accountId = payload.debtorAccountId,
        counterpartyId = ownAccount?.destinationAccountId,
        counterparty = payment?.let { FraudCounterpartyClientRequest("IBAN", it.creditorIban) },
        initiationMode = "CUSTOMER_PRESENT",
        channel = "MOBILE_APP",
        origin = "MCP_CLIENT_PROPOSAL",
        originClientId = mcpClientId,
        proposalAgeSeconds = Duration.between(createdAt, now).seconds.coerceAtLeast(0),
    )
}
