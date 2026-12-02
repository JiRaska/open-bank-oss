// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.application.port.out.ResourceOwnershipClient
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.infrastructure.client.McpConnectScaReceiptClient
import com.openbank.delegation.infrastructure.persistence.repository.HOSTED_IDLE_SECONDS
import com.openbank.delegation.infrastructure.persistence.repository.HOSTED_MCP_GRANT_LIFECYCLE
import com.openbank.delegation.infrastructure.persistence.repository.HOSTED_PROPOSAL_LIFECYCLE
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.McpConnectContext
import com.openbank.libs.security.McpConnectContextV2
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.net.URI
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Path("/api/v1/delegations/mcp-connect")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_API")
@Suppress("TooManyFunctions") // One internal protocol owns the same authenticated request and receipt binding.
class McpConnectIssuerResource(
    private val identity: SecurityIdentity,
    private val store: McpConnectRequestStore,
    private val ownership: ResourceOwnershipClient,
    @RestClient private val sca: McpConnectScaReceiptClient,
    @ConfigProperty(name = "openbank.delegation.mcp-connect-enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.delegation.mcp-hosted-absolute-lifetime-enabled", defaultValue = "false")
    private val hostedLifetimeEnabled: Boolean,
    @ConfigProperty(name = "quarkus.rest-client.mcp-connect-sca-receipt.url")
    scaReceiptOrigin: URI,
) {
    init {
        if (enabled) {
            require(
                scaReceiptOrigin.scheme == "https" &&
                    scaReceiptOrigin.host != null &&
                    scaReceiptOrigin.userInfo == null,
            ) { "MCP connect requires a trusted HTTPS origin for consumed SCA receipts" }
        }
    }

    @POST
    @Path("/requests")
    @Authorize(action = "delegation.mcp-connect.issuer.register")
    suspend fun register(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: Registration?,
    ): Map<String, Any?> = registerImpl(idempotencyKey, customerParty, body, includeHosted = false)

    @POST
    @Path("/requests-v2")
    @Authorize(action = "delegation.mcp-connect.issuer.register")
    suspend fun registerV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: Registration?,
    ): Map<String, Any?> = registerImpl(idempotencyKey, customerParty, body, includeHosted = true)

    private suspend fun registerImpl(
        idempotencyKey: String?,
        customerParty: String?,
        body: Registration?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        val request = requireNotNull(body) { "registration is required" }.toRequest()
        requireMcpConnectIdempotencyKey(idempotencyKey, request.requestRef)
        if (!store.register(request)) throw conflict()
        return envelope(request, "PENDING_SELECTION") + mapOf(
            "redirectHost" to request.redirectHost,
            "resource" to request.resource,
            "scopes" to request.scopes.sorted(),
        )
    }

    @POST
    @Path("/requests/{requestRef}/selection")
    @Authorize(action = "delegation.mcp-connect.issuer.selection")
    suspend fun selection(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: McpConnectRequestStore.Binding?,
    ): Map<String, Any?> = selectionImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = false)

    @POST
    @Path("/requests-v2/{requestRef}/selection")
    @Authorize(action = "delegation.mcp-connect.issuer.selection")
    suspend fun selectionV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: McpConnectRequestStore.Binding?,
    ): Map<String, Any?> = selectionImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = true)

    private suspend fun selectionImpl(
        idempotencyKey: String?,
        customerParty: String?,
        requestRef: String,
        body: McpConnectRequestStore.Binding?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        requireMcpConnectIdempotencyKey(idempotencyKey, requestRef)
        val review = find(requestRef, requireNotNull(body) { "binding is required" })
        val status = if (review.accounts.isEmpty()) "PENDING_SELECTION" else "SELECTED"
        return envelope(review.request, status) + ("accounts" to review.accounts)
    }

    @POST
    @Path("/requests/{requestRef}/challenge")
    @Authorize(action = "delegation.mcp-connect.issuer.challenge")
    suspend fun challenge(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: ChallengeBinding?,
    ): Map<String, Any?> = challengeImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = false)

    @POST
    @Path("/requests-v2/{requestRef}/challenge")
    @Authorize(action = "delegation.mcp-connect.issuer.challenge")
    suspend fun challengeV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: ChallengeBinding?,
    ): Map<String, Any?> = challengeImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = true)

    private suspend fun challengeImpl(
        idempotencyKey: String?,
        customerParty: String?,
        requestRef: String,
        body: ChallengeBinding?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        requireMcpConnectIdempotencyKey(idempotencyKey, requestRef)
        val link = requireNotNull(body) { "challenge binding is required" }
        val binding = McpConnectRequestStore.Binding(link.partyId, link.clientId, link.parJkt)
        val review = find(requestRef, binding)
        if (
            review.accounts.isEmpty() ||
            link.approvalRequestId != "mcp-connect:$requestRef" ||
            link.contextSha256 != contextOf(review).payloadSha256()
        ) {
            throw ForbiddenException("challenge does not match the committed review")
        }
        val challenge = McpConnectRequestStore.Challenge(link.challengeId, link.contextSha256)
        if (!store.bindChallenge(requestRef, binding, challenge)) throw conflict()
        return envelope(review.request, "CHALLENGE_BOUND") + mapOf(
            "challengeId" to link.challengeId,
            "approvalRequestId" to link.approvalRequestId,
            "contextSha256" to link.contextSha256,
        )
    }

    @POST
    @Path("/requests/{requestRef}/stage")
    @Authorize(action = "delegation.mcp-connect.issuer.stage")
    suspend fun stage(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: StagedRequest?,
    ): Map<String, Any?> = stageImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = false)

    @POST
    @Path("/requests-v2/{requestRef}/stage")
    @Authorize(action = "delegation.mcp-connect.issuer.stage")
    suspend fun stageV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: StagedRequest?,
    ): Map<String, Any?> = stageImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = true)

    private suspend fun stageImpl(
        idempotencyKey: String?,
        customerParty: String?,
        requestRef: String,
        body: StagedRequest?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        requireMcpConnectIdempotencyKey(idempotencyKey, requestRef)
        val link = requireNotNull(body) { "code binding is required" }
        val review = find(requestRef, link.binding())
        val stage = verifyConsumed(review, link)
        if (!store.stage(stage)) throw conflict()
        return stagedEnvelope(review, stage)
    }

    @POST
    @Path("/requests/staged")
    @Authorize(action = "delegation.mcp-connect.issuer.staged")
    suspend fun staged(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: CodeLookup?,
    ): Map<String, Any?> = stagedImpl(idempotencyKey, customerParty, body, includeHosted = false)

    @POST
    @Path("/requests-v2/staged")
    @Authorize(action = "delegation.mcp-connect.issuer.staged")
    suspend fun stagedV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: CodeLookup?,
    ): Map<String, Any?> = stagedImpl(idempotencyKey, customerParty, body, includeHosted = true)

    private suspend fun stagedImpl(
        idempotencyKey: String?,
        customerParty: String?,
        body: CodeLookup?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        val lookup = requireNotNull(body) { "code binding is required" }
        requireMcpConnectIdempotencyKey(idempotencyKey, lookup.codeBindingRef)
        require(REQUEST_REF.matches(lookup.codeBindingRef)) { "invalid code binding" }
        val binding = McpConnectRequestStore.Binding(lookup.partyId, lookup.clientId, lookup.parJkt)
        val review = store.findStaged(binding, lookup.codeBindingRef) ?: throw NotFoundException()
        val challenge = recordedChallenge(review)
        return stagedEnvelope(
            review,
            McpConnectRequestStore.StageBinding(review.request.requestRef, binding, challenge, lookup.codeBindingRef),
        )
    }

    @POST
    @Path("/requests/{requestRef}/activate")
    @Authorize(action = "delegation.mcp-connect.issuer.activate")
    suspend fun activate(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: StagedRequest?,
    ): Map<String, Any?> = activateImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = false)

    @POST
    @Path("/requests-v2/{requestRef}/activate")
    @Authorize(action = "delegation.mcp-connect.issuer.activate")
    suspend fun activateV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        @PathParam("requestRef") requestRef: String,
        body: StagedRequest?,
    ): Map<String, Any?> = activateImpl(idempotencyKey, customerParty, requestRef, body, includeHosted = true)

    private suspend fun activateImpl(
        idempotencyKey: String?,
        customerParty: String?,
        requestRef: String,
        body: StagedRequest?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        requireMcpConnectIdempotencyKey(idempotencyKey, requestRef)
        val link = requireNotNull(body) { "refresh family is required" }
        val hosted = hostedRefreshBinding(link, includeHosted)
        val family = requireNotNull(link.refreshFamilyRef) { "refresh family is required" }
        require(REQUEST_REF.matches(family)) { "invalid refresh family" }
        val review = find(requestRef, link.binding())
        val stage = verifyConsumed(review, link)
        for (account in review.accounts) {
            val verdict = ownership.verifyOwnership(link.partyId, DelegationResourceType.ACCOUNT, account.accountId)
            if (verdict != OwnershipVerdict.OWNED) throw ForbiddenException("account ownership is unavailable")
        }
        val receipt = store.activate(stage, family, hosted) ?: throw conflict()
        return stagedEnvelope(review, stage) + mapOf(
            "status" to "ACTIVE",
            "refreshFamilyRef" to family,
            "connectionId" to receipt.connectionId,
        ) + (receipt.grantLifetime()?.let { mapOf("grantLifetime" to it) } ?: emptyMap())
    }

    private fun hostedRefreshBinding(
        link: StagedRequest,
        includeHosted: Boolean,
    ): McpConnectRequestStore.HostedRefreshBinding? {
        require(
            link.lifecycle == null ||
                includeHosted &&
                link.lifecycle in setOf(HOSTED_MCP_GRANT_LIFECYCLE, HOSTED_PROPOSAL_LIFECYCLE),
        ) {
            "unsupported MCP grant lifecycle"
        }
        if (link.lifecycle == null) {
            require(link.hostedRefresh == null && link.idleTimeoutSeconds == null) {
                "unexpected hosted refresh binding"
            }
            return null
        }
        if (!hostedLifetimeEnabled) throw NotFoundException()
        require(
            link.idleTimeoutSeconds == HOSTED_IDLE_SECONDS ||
                (link.idleTimeoutSeconds == null && link.lifecycle == HOSTED_MCP_GRANT_LIFECYCLE),
        ) {
            "invalid hosted inactivity policy"
        }
        val binding = requireNotNull(link.hostedRefresh) { "hosted refresh binding is required" }
        require(HOSTED_SUBJECT.matches(binding.subject) && REQUEST_REF.matches(binding.digest)) {
            "invalid hosted refresh binding"
        }
        return McpConnectRequestStore.HostedRefreshBinding(
            binding.subject,
            binding.digest,
            link.lifecycle,
            link.idleTimeoutSeconds,
        )
    }

    @POST
    @Path("/requests/family-status")
    @Authorize(action = "delegation.mcp-connect.issuer.family-status")
    suspend fun familyStatus(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: FamilyLookup?,
    ): Map<String, Any?> = familyStatusImpl(idempotencyKey, customerParty, body, includeHosted = false)

    @POST
    @Path("/requests-v2/family-status")
    @Authorize(action = "delegation.mcp-connect.issuer.family-status")
    suspend fun familyStatusV2(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: FamilyLookup?,
    ): Map<String, Any?> = familyStatusImpl(idempotencyKey, customerParty, body, includeHosted = true)

    private suspend fun familyStatusImpl(
        idempotencyKey: String?,
        customerParty: String?,
        body: FamilyLookup?,
        includeHosted: Boolean,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        require(includeHosted || body?.parJkt != null) { "legacy MCP issuer requests require DPoP" }
        val lookup = requireNotNull(body) { "refresh family is required" }
        requireMcpConnectIdempotencyKey(idempotencyKey, lookup.refreshFamilyRef)
        require(REQUEST_REF.matches(lookup.refreshFamilyRef)) { "invalid refresh family" }
        val binding = McpConnectRequestStore.Binding(lookup.partyId, lookup.clientId, lookup.parJkt)
        val receipt = store.activeFamily(binding, lookup.refreshFamilyRef) ?: throw NotFoundException()
        val grantLifetime = receipt.grantLifetime()
        if (grantLifetime != null && (!includeHosted || !hostedLifetimeEnabled)) throw NotFoundException()
        return mapOf(
            "status" to "ACTIVE",
            "partyId" to lookup.partyId,
            "clientId" to lookup.clientId,
            "parJkt" to lookup.parJkt,
            "refreshFamilyRef" to lookup.refreshFamilyRef,
            "connectionId" to receipt.connectionId,
        ) + (grantLifetime?.let { mapOf("grantLifetime" to it) } ?: emptyMap())
    }

    @POST
    @Path("/requests-v2/rotate-hosted-refresh")
    @Authorize(action = "delegation.mcp-connect.issuer.rotate-hosted-refresh")
    suspend fun rotateHostedRefresh(
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerParty: String?,
        body: HostedRefreshRotation?,
    ): Map<String, Any?> {
        requireIssuer(customerParty)
        if (!hostedLifetimeEnabled) throw NotFoundException()
        val rotation = requireNotNull(body) { "hosted refresh rotation is required" }
        rotation.validate()
        requireMcpConnectIdempotencyKey(idempotencyKey, rotation.refreshFamilyRef)
        val binding = McpConnectRequestStore.Binding(rotation.partyId, rotation.clientId, rotation.parJkt)
        val current = McpConnectRequestStore.HostedRefreshBinding(
            rotation.subject,
            rotation.currentDigest,
            rotation.lifecycle,
        )
        val receipt = store.rotateHostedRefresh(binding, rotation.refreshFamilyRef, current, rotation.nextDigest)
            ?: throw NotFoundException()
        return mapOf(
            "status" to "ACTIVE",
            "partyId" to rotation.partyId,
            "clientId" to rotation.clientId,
            "parJkt" to rotation.parJkt,
            "refreshFamilyRef" to rotation.refreshFamilyRef,
            "connectionId" to receipt.connectionId,
            "grantLifetime" to receipt.grantLifetime(),
        )
    }

    private fun stagedEnvelope(
        review: McpConnectRequestStore.Review,
        stage: McpConnectRequestStore.StageBinding,
    ): Map<String, Any?> = envelope(review.request, "APPROVED_AWAITING_FAMILY") + mapOf(
        "redirectHost" to review.request.redirectHost,
        "resource" to review.request.resource,
        "scopes" to review.request.scopes.sorted(),
        "challengeId" to stage.challenge.challengeId,
        "contextSha256" to stage.challenge.contextSha256,
        "approvalRequestId" to "mcp-connect:${stage.requestRef}",
        "codeBindingRef" to stage.codeBindingRef,
    )

    private suspend fun verifyConsumed(
        review: McpConnectRequestStore.Review,
        link: StagedRequest,
    ): McpConnectRequestStore.StageBinding {
        require(REQUEST_REF.matches(link.codeBindingRef)) { "invalid code binding" }
        val expectedApprovalId = "mcp-connect:${review.request.requestRef}"
        val receipt = sca.read(link.challengeId)
        val matchesReview = review.challengeId == link.challengeId &&
            review.contextSha256 == link.contextSha256 &&
            link.approvalRequestId == expectedApprovalId
        val matchesChallenge = receipt.approvalRequestId == expectedApprovalId &&
            receipt.contextSha256 == link.contextSha256 &&
            receipt.challengeId == link.challengeId
        val matchesCustomer = receipt.purpose == "MCP_CLIENT_CONNECT" &&
            receipt.partyId == link.partyId &&
            receipt.decidedByPartyId == link.partyId &&
            receipt.consumedAt.isBefore(review.request.expiresAt)
        if (!matchesReview || !matchesChallenge || !matchesCustomer) {
            throw ForbiddenException("the consumed challenge does not match this connection")
        }
        return McpConnectRequestStore.StageBinding(
            review.request.requestRef,
            link.binding(),
            McpConnectRequestStore.Challenge(link.challengeId, link.contextSha256),
            link.codeBindingRef,
        )
    }

    private fun requireIssuer(customerParty: String?) {
        if (!enabled) throw NotFoundException()
        if (customerParty != null || !ServiceAccountIdentity.isClient(identity, setOf(KEYCLOAK_CONNECT_CLIENT))) {
            throw ForbiddenException("connect issuance is reserved to Keycloak")
        }
    }

    private suspend fun find(
        requestRef: String,
        binding: McpConnectRequestStore.Binding,
    ): McpConnectRequestStore.Review {
        if (!REQUEST_REF.matches(requestRef)) throw NotFoundException()
        return store.findForParty(binding.partyId, requestRef)?.takeIf {
            it.request.clientId == binding.clientId && it.request.parJkt == binding.parJkt
        } ?: throw NotFoundException()
    }

    private fun recordedChallenge(review: McpConnectRequestStore.Review): McpConnectRequestStore.Challenge {
        val id = review.challengeId
        val hash = review.contextSha256
        if (id == null || hash == null) throw conflict()
        return McpConnectRequestStore.Challenge(id, hash)
    }

    private fun envelope(request: McpConnectRequestStore.Request, status: String): Map<String, Any?> = mapOf(
        "requestRef" to request.requestRef,
        "partyId" to request.partyId,
        "clientId" to request.clientId,
        "parJkt" to request.parJkt,
        "expiresAtEpochSecond" to request.expiresAt.toEpochSecond(),
        "status" to status,
    )

    private fun contextOf(review: McpConnectRequestStore.Review): McpConnectContextV2 = with(review) {
        val base = McpConnectContext(
            request.clientId,
            request.redirectHost,
            request.resource,
            request.scopes.sorted().joinToString(" "),
            request.requestRef,
            request.expiresAt.toEpochSecond(),
        )
        McpConnectContextV2.of(
            base,
            request.partyId.toString(),
            request.parJkt,
            accounts.map { McpConnectContextV2.AccountScope(it.accountId.toString(), it.capabilities) },
        )
    }

    data class Registration(
        val requestRef: String,
        val partyId: UUID,
        val clientId: String,
        val parJkt: String?,
        val redirectHost: String,
        val resource: String,
        val scopes: Set<String?>,
        val expiresAtEpochSecond: Long,
    ) {
        fun toRequest(): McpConnectRequestStore.Request {
            require(REQUEST_REF.matches(requestRef) && (parJkt == null || JKT.matches(parJkt))) {
                "invalid connect binding"
            }
            require(clientId.isNotBlank() && clientId.length <= DelegationGrant.CLIENT_ID_MAX_LENGTH) {
                "invalid client"
            }
            require(redirectHost.isNotBlank() && redirectHost.length <= MAX_HOST_LENGTH) { "invalid redirect host" }
            require(resource.isNotBlank() && resource.length <= MAX_RESOURCE_LENGTH) { "invalid MCP resource" }
            val requestedScopes = scopes.mapIndexed { index, scope ->
                requireNotNull(scope) { "scopes[$index] must not be null" }
            }.toSet()
            require(
                requestedScopes.isNotEmpty() &&
                    requestedScopes.all(SCOPE::matches) &&
                    "offline_access" !in requestedScopes,
            ) {
                "invalid scopes"
            }
            val expiry = Instant.ofEpochSecond(expiresAtEpochSecond)
            require(!expiry.isAfter(Instant.now().plusSeconds(MAX_REQUEST_SECONDS))) { "invalid connect expiry" }
            return McpConnectRequestStore.Request(
                requestRef,
                partyId,
                clientId,
                parJkt,
                redirectHost,
                resource,
                requestedScopes,
                OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC),
            )
        }
    }

    data class ChallengeBinding(
        val partyId: UUID,
        val clientId: String,
        val parJkt: String?,
        val challengeId: UUID,
        val approvalRequestId: String,
        val contextSha256: String,
    )

    data class StagedRequest(
        val partyId: UUID,
        val clientId: String,
        val parJkt: String?,
        val challengeId: UUID,
        val approvalRequestId: String,
        val contextSha256: String,
        val codeBindingRef: String,
        val refreshFamilyRef: String? = null,
        val lifecycle: String? = null,
        val hostedRefresh: HostedRefresh? = null,
        val idleTimeoutSeconds: Long? = null,
    ) {
        fun binding() = McpConnectRequestStore.Binding(partyId, clientId, parJkt)
    }

    data class HostedRefresh(val subject: String, val digest: String)

    data class CodeLookup(val partyId: UUID, val clientId: String, val parJkt: String?, val codeBindingRef: String)

    data class FamilyLookup(val partyId: UUID, val clientId: String, val parJkt: String?, val refreshFamilyRef: String)

    data class HostedRefreshRotation(
        val partyId: UUID,
        val clientId: String,
        val parJkt: String,
        val refreshFamilyRef: String,
        val subject: String,
        val currentDigest: String,
        val nextDigest: String,
        val lifecycle: String = HOSTED_MCP_GRANT_LIFECYCLE,
    ) {
        fun validate() {
            require(lifecycle in setOf(HOSTED_MCP_GRANT_LIFECYCLE, HOSTED_PROPOSAL_LIFECYCLE)) {
                "unsupported MCP grant lifecycle"
            }
            require(clientId in HOSTED_BANK_ADAPTERS && JKT.matches(parJkt) && HOSTED_SUBJECT.matches(subject)) {
                "invalid hosted refresh identity"
            }
            require(listOf(refreshFamilyRef, currentDigest, nextDigest).all(REQUEST_REF::matches)) {
                "invalid hosted refresh references"
            }
            require(currentDigest != nextDigest) { "hosted refresh must rotate" }
        }
    }

    private companion object {
        val HOSTED_BANK_ADAPTERS = setOf("mcp-bank-hosted-chatgpt", "mcp-bank-hosted-claude")
        val HOSTED_SUBJECT = Regex("[A-Za-z0-9_:-]{1,255}")
        const val KEYCLOAK_CONNECT_CLIENT = "openbank-keycloak-mcp"
        const val MAX_HOST_LENGTH = 253
        const val MAX_RESOURCE_LENGTH = 2_048
        const val MAX_REQUEST_SECONDS = 300L
        val REQUEST_REF = Regex("^[0-9a-f]{64}$")
        val JKT = Regex("^[A-Za-z0-9_-]{43}$")
        val SCOPE = Regex("^[A-Za-z0-9._:/-]{1,100}$")
        fun conflict() = ClientErrorException("connect request is unavailable", Response.Status.CONFLICT)
    }
}

// The authority store already atomically checks natural references and the full immutable binding.
internal fun requireMcpConnectIdempotencyKey(key: String?, reference: String) {
    require(key == reference) { "Idempotency-Key must match the operation reference" }
}
