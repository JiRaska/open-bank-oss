// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.delegation.application.port.`in`.ResolveMcpClientGrantUseCase
import com.openbank.delegation.application.usecase.McpBalanceReadAuthorization
import com.openbank.delegation.application.usecase.McpBalanceReadGrantCheck
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.infrastructure.client.AccountOwnerResponse
import com.openbank.delegation.infrastructure.client.AccountServiceRestClient
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.account.Iban
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * ADR-0383 D3 — mcp-service's per-call lookup of the customer's `MCP_CLIENT` grants.
 *
 * Two independent identity checks, because this answer is what decides which of a customer's
 * accounts a third-party client may read: OPA admits only mcp-service's own service-account
 * (`delegation_rest_ext.rego`, reason `mcp-client-grant-resolve`), and this handler refuses every
 * other verified client id in code, so an advisory PDP (test profile, a broken bundle) does not
 * widen it. A request carrying the edge's customer-party header is refused too: this is not a
 * customer route and must never be proxied as one.
 *
 * `@RolesAllowed` is the authentication half: without it an anonymous request reached the handler
 * and was refused 403 by the identity guard, so "no token" and "wrong caller" were the same answer
 * and nothing proved a tokenless call is rejected as unauthenticated. Quarkus now answers 401 before
 * the handler runs. Both mcp realm templates grant `service-account-openbank-mcp` `ROLE_API`.
 * Proven over real HTTP by `McpClientGrantIdentityGuardIT` and the mcp-service pact replay.
 */
@Tag(name = "Delegations")
@Path("/api/v1/delegations/mcp-client")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class McpClientGrantResource(
    private val resolver: ResolveMcpClientGrantUseCase,
    private val balanceAuthorization: McpBalanceReadAuthorization,
    private val balanceGrantCheck: McpBalanceReadGrantCheck,
    @RestClient private val accounts: AccountServiceRestClient,
    @ConfigProperty(name = "openbank.delegation.mcp-connect-enabled", defaultValue = "false")
    private val connectionBindingEnabled: Boolean,
) {
    @Inject
    lateinit var identity: SecurityIdentity

    @Operation(summary = "Active MCP_CLIENT grants for (grantor party, client id, DPoP key thumbprint)")
    @POST
    @McpTransportOnly
    @Path("/resolve")
    @RolesAllowed("ROLE_API")
    @Authorize(action = "delegation.mcp-client.resolve")
    suspend fun resolve(
        request: ResolveMcpClientGrantRequest?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
    ): ResolveMcpClientGrantResponse {
        if (customerPartyId != null || !ServiceAccountIdentity.isClient(identity, setOf(MCP_SERVICE_CLIENT))) {
            throw ForbiddenException("MCP client grant resolution is reserved to mcp-service")
        }
        requireNotNull(request) { "request body is required" }
        val grantor = requireNotNull(request.grantorPartyId) { "grantorPartyId is required" }
        val clientId = request.clientId
        require(!clientId.isNullOrBlank() && clientId.length <= DelegationGrant.CLIENT_ID_MAX_LENGTH) {
            "clientId is required and at most ${DelegationGrant.CLIENT_ID_MAX_LENGTH} characters"
        }
        val jkt = request.keyThumbprint
        val connection = request.connectionId
        require(if (jkt == null) connection != null else JKT.matches(jkt)) { "invalid MCP credential binding" }
        requireMatchingMode(connection)
        val grants = when {
            jkt == null -> resolver.resolveHostedConnection(grantor, clientId, requireNotNull(connection))
            connection == null -> resolver.resolve(grantor, clientId, jkt)
            else -> resolver.resolveForConnection(grantor, clientId, jkt, connection)
        }
        return ResolveMcpClientGrantResponse(
            grants.map { grant ->
                val includeType = request.includeAccountTypes == true
                val includeIdentifiers = request.includeAccountIdentifiers == true
                val account = if (includeType || includeIdentifiers) verifiedAccount(grantor, grant) else null
                val iban = account?.accountNumber
                    ?.takeIf { includeIdentifiers && Iban.hasCanonicalShape(it) && Iban.isValid(it) }
                    ?.let(Iban::of)
                val type = account?.accountType?.takeIf { includeType && it in PERSONAL_ACCOUNT_TYPES }
                McpClientGrantDto.from(grant, type, iban)
            },
        )
    }

    @Suppress("TooGenericExceptionCaught") // absent optional metadata never widens the existing grant decision
    private suspend fun verifiedAccount(partyId: UUID, grant: DelegationGrant): AccountOwnerResponse? {
        if (grant.resourceType != DelegationResourceType.ACCOUNT ||
            !grant.hasCapability(DelegationCapability.ACCOUNT_VIEW_DETAILS)
        ) {
            return null
        }
        val account = try {
            accounts.getAccount(grant.resourceId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return account?.takeIf {
            it.id == grant.resourceId && it.partyId == partyId && it.accountType in PERSONAL_ACCOUNT_TYPES
        }
    }

    @Operation(summary = "Authorize one bound balance read for the internal token issuer")
    @POST
    @Path("/authorize-balance-read")
    @RolesAllowed("ROLE_API")
    @Authorize(action = "delegation.mcp-client.authorize-balance-read")
    suspend fun authorizeBalanceRead(
        request: McpBalanceReadAuthorization.VerifiedRequest?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: String?,
    ): McpBalanceReadAuthorization.Permit {
        if (customerPartyId != null || !ServiceAccountIdentity.isClient(identity, setOf(MCP_READ_ISSUER_CLIENT))) {
            throw ForbiddenException("MCP balance-read authorization is reserved to the token issuer")
        }
        requireNotNull(request) { "request body is required" }
        require(request.clientId.isNotBlank() && request.clientId.length <= DelegationGrant.CLIENT_ID_MAX_LENGTH) {
            "invalid clientId"
        }
        val thumbprint = request.keyThumbprint
        require(if (thumbprint == null) request.connectionId != null else JKT.matches(thumbprint)) {
            "invalid MCP credential binding"
        }
        require(PROOF_KEY.matches(request.proofKey)) { "invalid proof reference" }
        requireMcpConnectIdempotencyKey(idempotencyKey, request.proofKey)
        requireMatchingMode(request.connectionId)
        return balanceAuthorization.authorize(request) ?: throw ForbiddenException("MCP balance read is not authorized")
    }

    @Operation(summary = "Recheck the active grant for a certificate-bound balance read")
    @POST
    @Path("/check-balance-grant")
    @RolesAllowed("ROLE_API")
    @Authorize(action = "delegation.mcp-client.check-balance-grant")
    suspend fun checkBalanceGrant(
        request: McpBalanceReadGrantCheck.Binding?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: String?,
    ): Response {
        if (customerPartyId != null || !ServiceAccountIdentity.isClient(identity, setOf(MCP_BALANCE_READER_CLIENT))) {
            throw ForbiddenException("MCP balance grant checking is reserved to balance-service")
        }
        requireNotNull(request) { "request body is required" }
        require(request.clientId.isNotBlank() && request.clientId.length <= DelegationGrant.CLIENT_ID_MAX_LENGTH) {
            "invalid clientId"
        }
        requireMcpConnectIdempotencyKey(idempotencyKey, request.grantId.toString())
        requireMatchingMode(request.connectionId)
        if (!balanceGrantCheck.isActive(request)) throw ForbiddenException("MCP balance grant is not active")
        return Response.noContent().build()
    }

    private fun requireMatchingMode(connectionId: UUID?) {
        if (connectionBindingEnabled != (connectionId != null)) {
            throw ForbiddenException("connection binding is required by the active policy")
        }
    }

    private companion object {
        val PERSONAL_ACCOUNT_TYPES = setOf("CURRENT", "SAVINGS", "TERM_DEPOSIT")

        /** mcp-service's M2M client (`quarkus.oidc-client.m2m`), service-account-openbank-mcp. */
        const val MCP_SERVICE_CLIENT = "openbank-mcp"
        const val MCP_BALANCE_READER_CLIENT = "openbank-balance-mcp-reader"
        const val MCP_READ_ISSUER_CLIENT = "openbank-mcp-read-issuer"
        val PROOF_KEY = Regex("^[0-9a-f]{64}$")
        val JKT = Regex("^[A-Za-z0-9_-]{43}$")
    }
}

data class ResolveMcpClientGrantRequest(
    val grantorPartyId: UUID? = null,
    val clientId: String? = null,
    val keyThumbprint: String? = null,
    val connectionId: UUID? = null,
    val includeAccountTypes: Boolean? = null,
    val includeAccountIdentifiers: Boolean? = null,
)

/** Never the grant itself: no names, limits, approval policy or key thumbprint leave the service. */
data class ResolveMcpClientGrantResponse(val grants: List<McpClientGrantDto>)

data class McpClientGrantDto(
    val grantId: UUID,
    val resourceType: DelegationResourceType,
    val resourceId: UUID,
    val capabilities: Set<DelegationCapability>,
    val validTo: OffsetDateTime?,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val accountType: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val iban: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val bban: String? = null,
) {
    companion object {
        fun from(g: DelegationGrant, accountType: String? = null, iban: Iban? = null) = McpClientGrantDto(
            g.id,
            g.resourceType,
            g.resourceId,
            g.capabilities,
            g.validTo,
            accountType,
            iban?.value,
            iban?.bban,
        )
    }
}
