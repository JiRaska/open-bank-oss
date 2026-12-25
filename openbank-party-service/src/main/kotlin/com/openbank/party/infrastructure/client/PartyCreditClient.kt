// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.party.application.port.out.PartyLoanGuardPort
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/** lending-service's answer to "may this party be forgotten", read as party-service's own client. */
@RegisterRestClient(configKey = "lending-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/lending/parties")
@Produces(MediaType.APPLICATION_JSON)
interface PartyCreditRestClient {

    @GET
    @Path("/{partyId}/open-credit")
    fun openCredit(@PathParam("partyId") partyId: UUID): Uni<PartyOpenCreditBody>
}

/** Nullable on purpose: a body without the field is an unknown answer, never "no credit". */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PartyOpenCreditBody(val open: Boolean? = null)

/** Fail-closed like [PartyProtectionClient]: only an explicit `open: false` permits an erasure. */
@ApplicationScoped
class PartyCreditClient(@RestClient private val client: PartyCreditRestClient) : PartyLoanGuardPort {

    override suspend fun hasOpenCredit(partyId: UUID): Boolean =
        checkNotNull(client.openCredit(partyId).awaitSuspending().open) {
            "lending-service did not report whether party $partyId has open credit"
        }
}
