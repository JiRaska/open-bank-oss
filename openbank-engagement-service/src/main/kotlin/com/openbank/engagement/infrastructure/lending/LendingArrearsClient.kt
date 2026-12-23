// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.engagement.infrastructure.lending

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.engagement.application.port.out.PartyArrearsPort
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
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

@RegisterRestClient(configKey = "lending-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@Path("/api/v1/lending/parties")
@Produces(MediaType.APPLICATION_JSON)
interface LendingArrearsRestClient {
    @GET
    @Path("/{partyId}/arrears")
    fun arrears(@PathParam("partyId") partyId: UUID): Uni<PartyArrearsResponse>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class PartyArrearsResponse(val overdue: Boolean? = null)

/**
 * Failures stay failures. A missing `overdue` field is a failure too: an empty body must not
 * read as "no loan is overdue".
 */
@ApplicationScoped
class LendingArrearsClient(@RestClient private val client: LendingArrearsRestClient) : PartyArrearsPort {
    override suspend fun hasOverdueLoan(partyId: UUID): Boolean {
        val answer = client.arrears(partyId).awaitSuspending()
        return requireNotNull(answer.overdue) { "lending arrears read for $partyId returned no overdue flag" }
    }
}
