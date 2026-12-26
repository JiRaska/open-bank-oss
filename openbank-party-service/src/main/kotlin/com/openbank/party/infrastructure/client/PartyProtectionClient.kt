// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.party.application.port.out.PartyProtectionGuardPort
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
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/**
 * account-service's protected-account status of one party. Called as party-service's own client
 * (`openbank-party`), which account_rest_ext.rego admits to this read by name.
 */
@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/parties")
@Produces(MediaType.APPLICATION_JSON)
interface PartyProtectionRestClient {

    @GET
    @Path("/{partyId}/protection")
    fun protection(@PathParam("partyId") partyId: UUID): Uni<PartyProtectionBody>
}

/**
 * The one field the merge needs; the rest of the status is not bound. Nullable on purpose: an
 * account-service release without the field must read as "unknown", never as "nothing in progress".
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PartyProtectionBody(val requestInProgress: Boolean? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class ErrorBody(val code: String? = null)

/**
 * The #19284 merge guard. Fail-closed like [AccountServiceClient]: only an explicit
 * `requestInProgress: false`, or account-service's own "I hold nothing for this party" 404, permits a
 * merge. Any other answer (a 404 without that code is a missing route), a transport error and an
 * absent field throw.
 */
@ApplicationScoped
class PartyProtectionClient(
    @RestClient private val client: PartyProtectionRestClient,
    private val objectMapper: ObjectMapper,
) : PartyProtectionGuardPort {

    override suspend fun hasRequestInProgress(partyId: UUID): Boolean {
        val body = try {
            client.protection(partyId).awaitSuspending()
        } catch (failure: WebApplicationException) {
            if (!failure.response.saysPartyUnknown()) throw failure
            return false
        }
        return checkNotNull(body.requestInProgress) {
            "account-service did not report whether a request is in progress for party $partyId"
        }
    }

    private fun Response.saysPartyUnknown(): Boolean = status == Response.Status.NOT_FOUND.statusCode &&
        hasEntity() &&
        runCatching { objectMapper.readValue(readEntity(String::class.java), ErrorBody::class.java).code }
            .getOrNull() == PARTY_NOT_FOUND

    private companion object {
        /** account-service's ProtectionSubjectNotFoundException.PARTY_NOT_FOUND, pinned by the pact. */
        const val PARTY_NOT_FOUND = "PROTECTION_PARTY_NOT_FOUND"
    }
}
