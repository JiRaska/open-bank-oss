// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.application.port.out.ResourceOwnershipClient
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.infrastructure.persistence.repository.HOSTED_PAYMENT_PROPOSAL_SCOPE
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.libs.authz.Authorize
import com.openbank.libs.web.SyntheticTaintContext
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

@Path("/api/v1/delegations/mcp-connect/customer")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR")
class McpConnectCustomerResource(
    private val customerAccess: McpConnectCustomerAccess,
    private val store: McpConnectRequestStore,
    private val ownership: ResourceOwnershipClient,
    private val taint: SyntheticTaintContext,
) {
    @GET
    @Path("/requests")
    @Authorize(action = "delegation.mcp-connect.customer.read")
    suspend fun list(@HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?): Reviews {
        val party = customerAccess.requireCustomer(customerPartyId)
        val requests = store.listForParty(party).filter { it.request.parJkt != null }
        return Reviews(requests.map(Review::from))
    }

    @GET
    @Path("/requests-v2")
    @Authorize(action = "delegation.mcp-connect.customer.read")
    suspend fun listWithHosted(@HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?): Reviews =
        Reviews(store.listForParty(customerAccess.requireCustomer(customerPartyId)).map(Review::from))

    @GET
    @Path("/requests/{requestRef}")
    @Authorize(action = "delegation.mcp-connect.customer.read")
    suspend fun get(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @PathParam("requestRef") requestRef: String,
    ): Review = Review.from(find(customerAccess.requireCustomer(customerPartyId), requestRef, includeHosted = false))

    @GET
    @Path("/requests-v2/{requestRef}")
    @Authorize(action = "delegation.mcp-connect.customer.read")
    suspend fun getWithHosted(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @PathParam("requestRef") requestRef: String,
    ): Review = Review.from(find(customerAccess.requireCustomer(customerPartyId), requestRef, includeHosted = true))

    @PUT
    @Path("/requests/{requestRef}/selection")
    @Authorize(action = "delegation.mcp-connect.customer.select")
    suspend fun select(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @PathParam("requestRef") requestRef: String,
        selection: Selection?,
    ): Review = select(customerAccess.requireCustomer(customerPartyId), requestRef, selection, includeHosted = false)

    @PUT
    @Path("/requests-v2/{requestRef}/selection")
    @Authorize(action = "delegation.mcp-connect.customer.select")
    suspend fun selectWithHosted(
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @PathParam("requestRef") requestRef: String,
        selection: Selection?,
    ): Review = select(customerAccess.requireCustomer(customerPartyId), requestRef, selection, includeHosted = true)

    private suspend fun select(party: UUID, requestRef: String, selection: Selection?, includeHosted: Boolean): Review {
        val request = find(party, requestRef, includeHosted).request
        val accounts = requireNotNull(selection) { "selection is required" }.accounts.mapIndexed { index, account ->
            requireNotNull(account) { "accounts[$index] must not be null" }
        }
        require(accounts.size in 1..MAX_ACCOUNTS && accounts.map { it.accountId }.toSet().size == accounts.size) {
            "selection must contain distinct accounts"
        }
        // Bank-hosted adapters also use DPoP. The thumbprint alone does not imply direct-client consent.
        val canPropose = HOSTED_PAYMENT_PROPOSAL_SCOPE in request.scopes ||
            (request.parJkt != null && request.clientId !in BANK_HOSTED_CLIENTS)
        require(canPropose || accounts.none { "ACCOUNT_PROPOSE_PAYMENT" in it.capabilities }) {
            "hosted connection did not request payment proposal permission"
        }
        validateHostedSelection(request, accounts)
        for (account in accounts) {
            require(account.capabilities.isNotEmpty() && allowedCapabilities.containsAll(account.capabilities)) {
                "unsupported account capability"
            }
            val verdict = ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account.accountId)
            if (verdict != OwnershipVerdict.OWNED) {
                throw ForbiddenException("selected account ownership could not be established")
            }
        }
        if (!store.select(party, requestRef, accounts, taint.tainted)) {
            throw ClientErrorException("selection is unavailable", Response.Status.CONFLICT)
        }
        return Review.from(find(party, requestRef, includeHosted))
    }

    private fun validateHostedSelection(
        request: McpConnectRequestStore.Request,
        accounts: List<McpConnectRequestStore.AccountSelection>,
    ) {
        val scopes = request.scopes
        if (HOSTED_READ_SCOPE !in scopes && HOSTED_READ_PROPOSE_SCOPE !in scopes) return
        require(request.clientId in BANK_HOSTED_CLIENTS && request.parJkt != null) {
            "hosted profile requires a bound bank client"
        }
        if (HOSTED_READ_SCOPE in scopes) {
            require(
                scopes == setOf("openid", HOSTED_READ_SCOPE) &&
                    accounts.all { it.capabilities == setOf("ACCOUNT_READ_BALANCES") },
            ) {
                "select balance access for every account in this read-only connection"
            }
        } else {
            require(scopes == setOf("openid", HOSTED_READ_PROPOSE_SCOPE, HOSTED_PAYMENT_PROPOSAL_SCOPE)) {
                "unsupported hosted proposal profile"
            }
            require(
                accounts.all {
                    "ACCOUNT_READ_BALANCES" in it.capabilities &&
                        proposalCapabilities.containsAll(it.capabilities)
                } &&
                    accounts.any { "ACCOUNT_PROPOSE_PAYMENT" in it.capabilities },
            ) { "select balance access for every account and payment proposals for at least one account" }
        }
    }

    private suspend fun find(party: UUID, requestRef: String, includeHosted: Boolean): McpConnectRequestStore.Review {
        if (!REQUEST_REF.matches(requestRef)) throw NotFoundException()
        return store.findForParty(party, requestRef)
            ?.takeIf { includeHosted || it.request.parJkt != null } ?: throw NotFoundException()
    }

    data class Selection(val accounts: List<McpConnectRequestStore.AccountSelection?>)
    data class Reviews(val requests: List<Review>)
    data class Review(
        val requestRef: String,
        val partyId: UUID,
        val clientId: String,
        val redirectHost: String,
        val resource: String,
        val scopes: Set<String>,
        val parJkt: String?,
        val expiresAtEpochSecond: Long,
        val status: String,
        val accounts: List<McpConnectRequestStore.AccountSelection>,
        val challengeId: UUID?,
        val approvalRequestId: String?,
        val contextSha256: String?,
        @get:JsonInclude(JsonInclude.Include.NON_NULL) val parBinding: String? = null,
    ) {
        companion object {
            fun from(review: McpConnectRequestStore.Review): Review = with(review) {
                Review(
                    request.requestRef,
                    request.partyId,
                    request.clientId,
                    request.redirectHost,
                    request.resource,
                    request.scopes,
                    request.parJkt,
                    request.expiresAt.toEpochSecond(),
                    when {
                        connectionId != null -> "ACTIVE"
                        challengeId != null -> "CHALLENGE_BOUND"
                        accounts.isNotEmpty() -> "SELECTED"
                        else -> "PENDING_SELECTION"
                    },
                    accounts,
                    challengeId,
                    challengeId?.let { "mcp-connect:${request.requestRef}" },
                    contextSha256,
                    parBinding = if (request.parJkt == null) "confidential_client" else null,
                )
            }
        }
    }

    private companion object {
        const val MAX_ACCOUNTS = 20
        const val HOSTED_READ_SCOPE = "mcp:hosted:read:90d"
        const val HOSTED_READ_PROPOSE_SCOPE = "mcp:hosted:read-propose:90d"
        val proposalCapabilities = setOf("ACCOUNT_READ_BALANCES", "ACCOUNT_VIEW_DETAILS", "ACCOUNT_PROPOSE_PAYMENT")
        val BANK_HOSTED_CLIENTS = setOf("mcp-bank-hosted-chatgpt", "mcp-bank-hosted-claude")
        val REQUEST_REF = Regex("^[0-9a-f]{64}$")
        val allowedCapabilities = DelegationGrant.MCP_CLIENT_PERMITTED_CAPABILITIES
            .map(DelegationCapability::name).toSet()
    }
}
