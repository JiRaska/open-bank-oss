// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.PayerDirectory
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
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

/** party-service, for the payer's name on a payment order and nothing else about the party. */
@RegisterRestClient(configKey = "party-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/parties")
@Produces(MediaType.APPLICATION_JSON)
interface PartyServiceRestClient {
    @GET
    @Path("/{id}/payer-name")
    fun payerName(@PathParam("id") partyId: String): Uni<PayerNameRestResponse>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class PayerNameRestResponse(val legalName: String? = null)

private const val PARTY_TIMEOUT_MS = 3_000L

@ApplicationScoped
@ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Payer lookup returns a missing party immediately on 404")
class PartyServiceGateway(@RestClient private val rest: PartyServiceRestClient) {
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Timeout(PARTY_TIMEOUT_MS)
    suspend fun payerName(partyId: String): String? = try {
        requireNotNull(rest.payerName(partyId).awaitSuspending().legalName) { "party without a name" }
    } catch (e: WebApplicationException) {
        if (e.response.status != HTTP_NOT_FOUND) throw e
        null
    }

    private companion object {
        const val HTTP_NOT_FOUND = 404
    }
}

@ApplicationScoped
class RestPayerDirectory(private val gateway: PartyServiceGateway) : PayerDirectory {
    override suspend fun nameOf(partyId: String): String? =
        authoritative("party-service") { gateway.payerName(partyId) }
}
