// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.customeredge.infrastructure.webauthn.nativeMcpAppOwner
import com.openbank.libs.authz.Authorize
import io.quarkus.logging.Log
import io.smallrye.common.annotation.Blocking
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

/**
 * The customer's own Czech protected account (o.s.ř. §304c), read-only.
 *
 * Who: only the first-party app's own session ([nativeMcpAppOwner]). A request acting for someone
 * else (`X-Acting-For`), a delegated or exchanged token (`act`) and any other client are refused
 * with 403; the OPA policy vetoes the token cases independently. The party is the token's explicit
 * `party_id` claim, never `sub` and never client-supplied: a protected account belongs to a
 * natural-person debtor.
 *
 * An unknown status is never reported as "none": the customer is told NONE only when account-service said so about the
 * customer's surviving party. A merge that cannot be verified
 * ([PartyMergeResolver.resolveVerified]), a 404 without account-service's own unknown-party code (a
 * missing route during a rollout or rollback) and an unusable answer are all 502.
 *
 * NONE can still be wrong in two known cases. A request in progress on a party that was later
 * merged stays with the retired party, so the survivor reads NONE (#19284). And a verified "not
 * merged" answer may be up to 300 seconds old, so a merge within that window is not seen yet.
 *
 * What: a strict PROJECTION of account-service's `GET /api/v1/parties/{partyId}/protection`.
 * Only the fields named in [projectStatus] leave the edge; everything else account-service may
 * return (staff identities, court notice, evidence versions, request ids) is dropped here, so a
 * richer upstream answer cannot widen what the app sees.
 *
 * Per-account: `/me/protected-account/accounts/{accountId}` answers 404 unless [accountId] is the
 * caller's own designated protected account — the same answer for "not protected" and "not
 * yours", so the route cannot be used to probe other customers' accounts.
 *
 * The class path is the full route, not `/customer/v1/me`: JAX-RS matches the most specific
 * class path first, so a bare `/me` root here would shadow every other `/me/...` route.
 *
 * Upstream failures are NOT passed through: they become a bare 502, so an account-service error
 * body never reaches the client.
 */
@Path("/customer/v1/me/protected-account")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_CUSTOMER")
class CustomerProtectedAccountResource(
    private val upstream: UpstreamClient,
    private val partyMergeResolver: PartyMergeResolver,
) {

    @Inject
    lateinit var jwt: JsonWebToken

    @Inject
    lateinit var objectMapper: ObjectMapper

    @Context
    lateinit var requestHeaders: HttpHeaders

    @ConfigProperty(name = "openbank.edge.account-service-url")
    lateinit var accountServiceUrl: String

    @GET
    @Authorize(action = "customer.protectedAccount.read")
    @Blocking
    fun status(): Response {
        val status = fetch(appSessionParty()) ?: return upstreamUnavailable()
        return Response.ok(objectMapper.writeValueAsString(status)).type(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").build()
    }

    @GET
    @Path("/accounts/{accountId}")
    @Authorize(action = "customer.protectedAccount.read")
    @Blocking
    fun forAccount(@PathParam("accountId") accountId: String?): Response {
        val party = appSessionParty()
        val wanted = accountId?.let(::parseAccountId) ?: return notFound()
        val status = fetch(party) ?: return upstreamUnavailable()
        val designated = status.path("designatedAccountId").asText(null)
        if (!status.path("protected").asBoolean(false) || designated != wanted.toString()) return notFound()
        return Response.ok(objectMapper.writeValueAsString(status)).type(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").build()
    }

    /** The projected status, NONE when account-service does not know the party, null when unknown. */
    private fun fetch(claimed: UUID): ObjectNode? {
        val party = partyMergeResolver.resolveVerified(claimed) ?: return null
        val response = upstream.get("$accountServiceUrl/api/v1/parties/$party/protection", party.toString())
        return when (response.status) {
            Response.Status.OK.statusCode -> parseObject(response.entity as? String)?.let(::projectStatus)
            Response.Status.NOT_FOUND.statusCode ->
                parseObject(response.entity as? String)
                    ?.takeIf { it.path("code").asText() == UNKNOWN_PARTY_CODE }
                    ?.let { none() }
            else -> null
        }
    }

    private fun none(): ObjectNode =
        objectMapper.createObjectNode().put("protected", false).put("status", CustomerProtectionStatus.NONE.name)

    private fun parseObject(body: String?): JsonNode? =
        body?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }?.takeIf { it.isObject }

    internal fun projectStatus(upstream: JsonNode): ObjectNode? {
        val status = parseStatus(upstream) ?: return null
        val active = status == CustomerProtectionStatus.ACTIVE
        val designated = upstream.path("designatedAccountId")
        val accountId = designated.takeIf { it.isTextual }?.asText()?.let(::parseAccountId)
        if (active && accountId == null) return null
        if (!active && !designated.isNull && !designated.isMissingNode) return null

        val out = objectMapper.createObjectNode()
            .put("protected", active)
            .put("status", status.name)
        accountId?.let { out.put("designatedAccountId", it.toString()) }
        if (active) upstream.path("designatedAt").takeIf { it.isTextual }?.let { out.put("designatedAt", it.asText()) }
        MONEY_FIELDS.forEach { field ->
            money(upstream.path(field))?.let { out.set<JsonNode>(field, it) }
        }
        return out
    }

    /** Amounts as account-service writes them: a decimal string/number, or `{amount, currency}` only. */
    private fun money(node: JsonNode): JsonNode? = when {
        node.isTextual || node.isNumber -> node
        node.isObject -> objectMapper.createObjectNode().also { o ->
            node.path("amount").takeIf { it.isTextual || it.isNumber }?.let { o.set<JsonNode>("amount", it) }
            node.path("currency").takeIf { it.isTextual }?.let { o.set<JsonNode>("currency", it) }
        }.takeIf { it.has("amount") }
        else -> null
    }

    private fun parseAccountId(value: String): UUID? =
        runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString().equals(value, ignoreCase = true) }

    private fun appSessionParty(): UUID =
        nativeMcpAppOwner(jwt, requestHeaders.getHeaderString(CustomerEdgeResource.ACTING_FOR_HEADER))?.partyId
            ?: throw ForbiddenException("The protected account is shown only in the customer's own app session")

    private fun notFound(): Response = Response.status(Response.Status.NOT_FOUND)
        .entity("""{"error":"NOT_FOUND"}""").type(MediaType.APPLICATION_JSON)
        .header("Cache-Control", "no-store").build()

    private fun upstreamUnavailable(): Response = Response.status(Response.Status.BAD_GATEWAY)
        .entity("""{"error":"upstream unavailable"}""").type(MediaType.APPLICATION_JSON)
        .header("Cache-Control", "no-store").build()

    /** The closed set the app sees; account-service's internal lifecycle never reaches the client. */
    enum class CustomerProtectionStatus { ACTIVE, PENDING, ENDING, NONE }

    internal companion object {
        private val PENDING_STATES = setOf(
            "AWAITING_COURT_NOTICE",
            "READY",
            "PENDING_APPROVAL",
            "OPENING",
        )
        // account-service's ProtectionSubjectNotFoundException.PARTY_NOT_FOUND, pinned by the pact.
        private const val UNKNOWN_PARTY_CODE = "PROTECTION_PARTY_NOT_FOUND"
        private val NONE_STATES = setOf("WITHDRAWN", "NONE")
        private val ENUM_SHAPE = Regex("[A-Z][A-Z0-9_]{0,63}")

        private fun parseStatus(upstream: JsonNode): CustomerProtectionStatus? {
            val protected = upstream.path("protected")
            if (!protected.isBoolean) return null
            val rawStatus = upstream.path("status")
            val status = when {
                // An explicit null is account-service's "no request"; an absent field says nothing.
                rawStatus.isNull -> CustomerProtectionStatus.NONE
                rawStatus.isTextual -> withWithdrawal(customerStatus(rawStatus.asText()), upstream) ?: return null
                else -> return null
            }
            return status.takeIf { protected.booleanValue() == (it == CustomerProtectionStatus.ACTIVE) }
        }

        /** A request still in progress whose withdrawal awaits a decision is ending, not pending. */
        private fun withWithdrawal(
            status: CustomerProtectionStatus,
            upstream: JsonNode,
        ): CustomerProtectionStatus? {
            val pending = upstream.path("withdrawalPending")
            if (!pending.isBoolean && !pending.isMissingNode && !pending.isNull) return null
            val ending = status == CustomerProtectionStatus.PENDING && pending.asBoolean(false)
            return if (ending) CustomerProtectionStatus.ENDING else status
        }

        /** Unknown internal states stay pending and never reach the client. */
        private fun customerStatus(raw: String): CustomerProtectionStatus = when (raw) {
            in NONE_STATES -> CustomerProtectionStatus.NONE
            "ESTABLISHED" -> CustomerProtectionStatus.ACTIVE
            in PENDING_STATES -> CustomerProtectionStatus.PENDING
            else -> {
                val shown = if (ENUM_SHAPE.matches(raw)) raw else "<not-an-enum>"
                Log.warnf("unknown protected-account status %s mapped to PENDING", shown)
                CustomerProtectionStatus.PENDING
            }
        }

        /** The client-visible subset omits the back-office request id. */
        val MONEY_FIELDS = listOf("protectedAmount", "remaining")
    }
}
