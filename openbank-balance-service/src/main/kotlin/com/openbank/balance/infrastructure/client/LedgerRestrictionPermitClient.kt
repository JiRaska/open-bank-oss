// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LedgerPermitRevocation
import com.openbank.balance.application.port.out.PermitRequest
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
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
// ADR-0397 D2: the restriction fence admits balance's OWN principal only. This client's bearer is
// minted by the NAMED oidc-client `ledger-restriction` (Keycloak client `openbank-balance`, ROLE_API
// only) - never the shared `openbank-services` default client, which ledger_rest_ext.rego denies.
@OidcClientFilter("ledger-restriction")
@Path("/api/v1/ledger/restrictions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface LedgerRestrictionPermitClient {
    @GET
    @Path("/accounts/{accountId}")
    fun account(@PathParam("accountId") accountId: UUID): Uni<RestrictionAccountClientResponse>

    @POST
    @Path("/permits/{transactionId}/revocation")
    fun revoke(
        @PathParam("transactionId") transactionId: UUID,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        @QueryParam("accountId") accountId: UUID,
        @QueryParam("currency") currency: String,
    ): Uni<PermitRevocationClientResponse>

    @POST
    @Path("/permits")
    fun issue(
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        body: PermitClientRequest,
    ): Uni<PermitClientResponse>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class RestrictionAccountClientResponse(
    val accountId: UUID? = null,
    val enrolled: Boolean? = null,
    val revision: Long? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PermitRevocationClientResponse(val outcome: String? = null)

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
    private val identity: LedgerRestrictionIdentity,
) : LedgerPermitPort {
    /** 200 either way; an explicit enrolled=false is the only "not fenced" answer (a 404 is an error). */
    override suspend fun accountRevision(accountId: UUID): Long? {
        identity.requireConfigured()
        val response = client.account(accountId).awaitSuspending()
        return when (response.enrolled) {
            false -> null
            true -> checkNotNull(response.revision) { "ledger reported an enrolled account without a revision" }
            null -> error("ledger response carries no enrolled flag")
        }
    }

    override suspend fun revoke(accountId: UUID, currency: String, transactionId: UUID): LedgerPermitRevocation {
        identity.requireConfigured()
        return LedgerPermitRevocation.valueOf(
            checkNotNull(
                client.revoke(
                    transactionId,
                    transactionId.toString(),
                    accountId,
                    currency,
                ).awaitSuspending().outcome,
            ) {
                "ledger revocation outcome missing"
            },
        )
    }

    override suspend fun issue(request: PermitRequest): Boolean {
        identity.requireConfigured()
        return issueChecked(request)
    }

    private suspend fun issueChecked(request: PermitRequest): Boolean = try {
        client.issue(
            request.transactionId.toString(),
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
        const val CONFLICT = 409
    }
}
