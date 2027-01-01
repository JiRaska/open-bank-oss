// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.PsuApprovalClient
import com.openbank.psd2.application.port.out.PsuDecision
import com.openbank.psd2.domain.model.Initiation
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/**
 * sca-service, as Keycloak client `openbank-psd2`: it may raise and spend challenges named `psd2-…` only,
 * and nobody else may (sca-service `ReservedNamespace.PSD2`).
 */
@RegisterRestClient(configKey = "sca-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/sca/challenges")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface ScaServiceRestClient {
    @POST
    fun initiate(request: ScaInitiateRequest): Uni<ScaChallengeRestResponse>

    @POST
    @Path("/{id}/consume")
    fun consume(@PathParam("id") id: UUID, request: ScaConsumeRequest): Uni<ScaChallengeRestResponse>
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ScaInitiateRequest(val partyId: String, val purpose: String, val dynamicLinkingData: ScaLinking)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ScaLinking(
    val approvalRequestId: String,
    val reference: String? = null,
    val amount: String? = null,
    val currency: String? = null,
    val creditorIban: String? = null,
    val creditorName: String? = null,
    val payloadSha256: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ScaConsumeRequest(
    val partyId: String,
    val approvalRequestId: String,
    val reference: String? = null,
    val amount: String? = null,
    val currency: String? = null,
    /** The creditor IBAN; the initiate request names the same value `creditorIban`. */
    val creditor: String? = null,
    val payloadSha256: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ScaChallengeRestResponse(val id: UUID? = null, val status: String? = null, val consumedAt: String? = null)

private const val SCA_TIMEOUT_MS = 3000L

@ApplicationScoped
@ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Challenge creation and consumption must not be replayed")
class ScaServiceGateway(@RestClient private val rest: ScaServiceRestClient, private val json: ObjectMapper) {

    /** Not retried here; sca-service returns the still-open challenge when the TPP asks again. */
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(SCA_TIMEOUT_MS)
    suspend fun initiate(request: ScaInitiateRequest): UUID =
        requireNotNull(rest.initiate(request).awaitSuspending().id) { "challenge without an id" }

    /** Never retried: a repeated answer to a spent challenge reads differently from the first one. */
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(SCA_TIMEOUT_MS)
    suspend fun consume(challengeId: UUID, request: ScaConsumeRequest): PsuDecision = try {
        val challenge = rest.consume(challengeId, request).awaitSuspending()
        // A 2xx without the consumption is not an approval (202: parked for a second pair of eyes).
        check(challenge.status == "COMPLETED" && challenge.consumedAt != null) { "challenge was not consumed" }
        PsuDecision.APPROVED
    } catch (e: WebApplicationException) {
        when (e.response.status) {
            HTTP_BAD_REQUEST -> if (codeOf(e) == "SCA_CHALLENGE_PENDING") PsuDecision.PENDING else PsuDecision.REFUSED
            HTTP_CONFLICT -> PsuDecision.NOT_SPENDABLE
            HTTP_UNPROCESSABLE -> PsuDecision.EXPIRED
            else -> throw e
        }
    }

    /** An unreadable refusal is no refusal: the error propagates and the caller fails closed. */
    private fun codeOf(e: WebApplicationException): String =
        requireNotNull(json.readTree(e.response.readEntity(String::class.java))?.get("code")?.textValue()) {
            "refusal without a code"
        }

    private companion object {
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_CONFLICT = 409
        const val HTTP_UNPROCESSABLE = 422
    }
}

@ApplicationScoped
class RestPsuApprovalClient(private val gateway: ScaServiceGateway) : PsuApprovalClient {

    // A CONSENT_GRANT signature covers `reference`, so the id is stated there as well.
    override suspend fun requestConsentApproval(partyId: String, consentId: String): UUID = authoritative(UPSTREAM) {
        val id = consentApproval(consentId)
        gateway.initiate(ScaInitiateRequest(partyId, "CONSENT_GRANT", ScaLinking(id, reference = id)))
    }

    override suspend fun spendConsentApproval(challengeId: UUID, partyId: String, consentId: String): PsuDecision =
        authoritative(UPSTREAM) {
            val id = consentApproval(consentId)
            gateway.consume(challengeId, ScaConsumeRequest(partyId, id, reference = id))
        }

    // The PSU's device shows the amount and the payee, and signs them together with the payload hash.
    override suspend fun requestPaymentApproval(initiation: Initiation): UUID = authoritative(UPSTREAM) {
        val order = initiation.instruction
        val linking = ScaLinking(
            approvalRequestId = paymentApproval(initiation),
            amount = order.amount.toPlainString(),
            currency = order.currency,
            creditorIban = order.creditorIban,
            creditorName = order.creditorName,
            payloadSha256 = order.sha256(),
        )
        gateway.initiate(ScaInitiateRequest(initiation.payer.partyId, "APPROVAL", linking))
    }

    override suspend fun spendPaymentApproval(challengeId: UUID, initiation: Initiation): PsuDecision =
        authoritative(UPSTREAM) {
            val order = initiation.instruction
            gateway.consume(
                challengeId,
                ScaConsumeRequest(
                    partyId = initiation.payer.partyId,
                    approvalRequestId = paymentApproval(initiation),
                    amount = order.amount.toPlainString(),
                    currency = order.currency,
                    creditor = order.creditorIban,
                    payloadSha256 = order.sha256(),
                ),
            )
        }

    private fun paymentApproval(initiation: Initiation) = "psd2-payment:${initiation.id}"

    private fun consentApproval(consentId: String) = "psd2-consent:$consentId"

    private companion object {
        const val UPSTREAM = "sca-service"
    }
}
