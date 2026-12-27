// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.delegation.application.port.out.ScaChallengeClient
import com.openbank.delegation.application.port.out.ScaChallengeSnapshot
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

// sca-service's ScaChallengeResponse carries method/expiresAt/completedAt/consumedAt/attempt
// counters too; this client only needs four fields and must not break when that DTO grows.
@JsonIgnoreProperties(ignoreUnknown = true)
data class ScaChallengeClientResponse(val id: UUID, val partyId: UUID, val purpose: String, val status: String)

/** Mirrors sca-service's ConsumeScaRequest. Only the party is stated: a delegation challenge
 *  carries no dynamic-linking data, and sca-service authorises an unlinked challenge exactly
 *  when the consume states no operation. */
data class ConsumeScaChallengeRequest(val partyId: UUID, val reference: String? = null)

@Path("/api/v1/sca/challenges")
/**
 * Carries the shared `openbank-services` client-credentials token. Every endpoint this client
 * reaches is `@RolesAllowed`, so without the filter the call goes out with no Authorization header
 * and 401s — which the caller then reports as its fail-closed verdict, not as a misconfiguration.
 *
 * Invisible to this repo's tests: they all mock the client interface, so nothing exercises the
 * wire. It surfaced only against the deployed sandbox, where the offer refused every grant with
 * "ownership could not be established" while the underlying cause was `Unauthorized, status
 * code 401` in the pod log.
 */
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@RegisterRestClient(configKey = "sca-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
interface ScaServiceRestClient {
    @GET
    @Path("/{id}")
    suspend fun getChallenge(@PathParam("id") id: UUID): ScaChallengeClientResponse

    @POST
    @Path("/{id}/consume")
    suspend fun consumeChallenge(
        @PathParam("id") id: UUID,
        request: ConsumeScaChallengeRequest,
    ): ScaChallengeClientResponse
}

@ApplicationScoped
class ResilientScaChallengeClient @Inject constructor(@RestClient private val client: ScaServiceRestClient) :
    ScaChallengeClient {

    // An unknown challenge is an answer, not an outage. Counting it would let a few made-up ids open
    // the breaker and refuse every customer's ceremony (#19337).
    @Timeout(2000)
    @Retry(
        maxRetries = 2,
        delay = 200,
        jitter = 100,
        retryOn = [Exception::class],
        abortOn = [NotFoundException::class],
    )
    @CircuitBreaker(
        requestVolumeThreshold = 10,
        failureRatio = 0.5,
        delay = 5000,
        successThreshold = 2,
        skipOn = [NotFoundException::class],
    )
    override suspend fun getChallenge(challengeId: UUID): ScaChallengeSnapshot = try {
        client.getChallenge(challengeId).toSnapshot()
    } catch (e: WebApplicationException) {
        throw if (e.isDownstreamNotFound()) NotFoundException("no SCA challenge $challengeId", e) else e
    }

    // No @Retry: consume is a state change, not a query. sca-service answers 409
    // (ScaChallengeAlreadyConsumedException) on a second attempt, so a retried consume that
    // actually succeeded the first time would surface as a spurious ceremony failure.
    @Timeout(2000)
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    override suspend fun consumeChallenge(
        challengeId: UUID,
        expectedPartyId: UUID,
        reference: String?,
    ): ScaChallengeSnapshot =
        client.consumeChallenge(challengeId, ConsumeScaChallengeRequest(expectedPartyId, reference)).toSnapshot()

    private fun ScaChallengeClientResponse.toSnapshot() = ScaChallengeSnapshot(
        id = id,
        partyId = partyId,
        purpose = purpose,
        status = status,
    )
}
