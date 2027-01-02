// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.anacredit.application.port.out.DebtorTypePort
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/** `GET /api/v1/parties/{id}`, read only for the party's type. */
@RegisterRestClient(configKey = "party-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@Path("/api/v1/parties")
@Produces(MediaType.APPLICATION_JSON)
interface PartyTypeRestClient {

    @GET
    @Path("/{id}")
    fun getParty(@PathParam("id") id: UUID): Uni<PartyTypeResponse>
}

/** The party detail also carries names and contacts; binding the type alone keeps them out of this service. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PartyTypeResponse(val partyType: String? = null)

@ApplicationScoped
class PartyTypeAdapter(@RestClient private val client: PartyTypeRestClient) : DebtorTypePort {

    override suspend fun typeOf(partyId: UUID): CounterpartyType? = readSource("party") {
        try {
            client.getParty(partyId).awaitSuspending()
        } catch (e: WebApplicationException) {
            if (e.response?.status != NOT_FOUND) throw e
            PartyTypeResponse(null)
        }
    }.partyType?.let(::toCounterpartyType)

    companion object {
        private const val NOT_FOUND = 404

        /** A sole trader is a natural person who trades, so AnaCredit does not cover them. */
        fun toCounterpartyType(partyType: String): CounterpartyType? = when (partyType) {
            "INDIVIDUAL", "SOLE_TRADER" -> CounterpartyType.NATURAL_PERSON
            "COMPANY", "TRUST" -> CounterpartyType.LEGAL_ENTITY
            else -> null
        }
    }
}
