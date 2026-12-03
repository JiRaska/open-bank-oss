// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.PermitRequest
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.util.UUID

/** Ledger restriction fence: read an account's restriction revision, request one posting permit. */
@RegisterRestClient(configKey = "ledger-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@Path("/api/v1/ledger/restrictions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface LedgerRestrictionPermitClient {
    @GET
    @Path("/accounts/{accountId}")
    fun account(@PathParam("accountId") accountId: UUID): Uni<RestrictionAccountClientResponse>

    @POST
    @Path("/permits")
    fun issue(body: PermitClientRequest): Uni<PermitClientResponse>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class RestrictionAccountClientResponse(val accountId: UUID? = null, val revision: Long? = null)

data class PermitClientRequest(
    val accountId: UUID,
    val currency: String,
    val amount: BigDecimal,
    val transactionId: UUID,
    val accountRevision: Long,
    val verificationRef: UUID,
    val actorPartyId: UUID,
    val reservationRef: UUID,
    val expiresAt: String,
    val posting: Map<String, Any?>,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PermitClientResponse(val issued: Boolean? = null)

@ApplicationScoped
class LedgerRestrictionPermitAdapter(
    @RestClient private val client: LedgerRestrictionPermitClient,
) : LedgerPermitPort {
    override suspend fun accountRevision(accountId: UUID): Long? = try {
        client.account(accountId).awaitSuspending().revision
    } catch (e: WebApplicationException) {
        if (e.response.status == NOT_FOUND) null else throw e
    }

    override suspend fun issue(request: PermitRequest): Boolean = try {
        client.issue(
            PermitClientRequest(
                accountId = request.accountId,
                currency = request.currency,
                amount = request.amount,
                transactionId = request.transactionId,
                accountRevision = request.accountRevision,
                verificationRef = request.verificationRef,
                actorPartyId = request.actorPartyId,
                reservationRef = request.reservationRef,
                expiresAt = request.expiresAt.toString(),
                posting = request.posting,
            ),
        ).awaitSuspending().issued == true
    } catch (e: WebApplicationException) {
        // 409 is the ledger's refusal; anything else is an outage and must surface as one.
        if (e.response.status == CONFLICT) false else throw e
    }

    private companion object {
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
