// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.Authorize
import io.smallrye.common.annotation.Blocking
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0400 D4/D5 — the customer's controls over one connected assistant's access to one account:
 * its spending mandate, and an earlier end for that account's scope.
 *
 * Its own class so the shared customer resource does not grow further, and so the connection
 * list/activity/revoke routes stay where they are. Three rules, each enforced here AND upstream:
 * - **App session only.** Only the first-party app's own login (`azp` openbank-app, audienced to the
 *   edge, no `act`, not acting for a company) may read or change a mandate; an assistant's token or
 *   an exchanged token never can (OPA `customer.mcp-connect.*` requires the same).
 * - **The party comes from the token,** never from the client; delegation-service re-checks that the
 *   grant belongs to it.
 * - **Only known fields are forwarded.** The body is re-built from a closed DTO, so a client cannot
 *   smuggle a party id or anything else to the store. A widening's `scaChallengeId` is passed
 *   through; delegation-service CONSUMES it against the new mandate's hash, so the edge never
 *   decides whether SCA was enough.
 */
@Path("/customer/v1/mcp/grants/{grantId}")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_CUSTOMER")
class CustomerMcpMandateResource(
    private val upstream: UpstreamClient,
    private val partyMergeResolver: PartyMergeResolver,
    private val objectMapper: ObjectMapper,
) {
    @Inject
    lateinit var jwt: JsonWebToken

    @Context
    lateinit var requestHeaders: HttpHeaders

    @ConfigProperty(
        name = "openbank.edge.delegation-service-url",
        defaultValue = "http://delegation-service.delegation.svc:8126",
    )
    lateinit var delegationServiceUrl: String

    @field:ConfigProperty(name = "openbank.edge.mcp-connect-enabled", defaultValue = "false")
    var mcpConnectEnabled: Boolean = false

    @GET
    @Path("/spending-mandate")
    @Authorize(action = "customer.mcp-connect.mandate.read")
    @Blocking
    fun getMandate(@PathParam("grantId") grantId: UUID): Response = withCustomer { party ->
        relay(upstream.get(mandateUrl(grantId), party.toString()))
    }

    @PUT
    @Path("/spending-mandate")
    @Authorize(action = "customer.mcp-connect.mandate.write")
    @Blocking
    fun putMandate(@PathParam("grantId") grantId: UUID, body: MandateRequest?): Response = withCustomer { party ->
        val request = body ?: return@withCustomer problem(Response.Status.BAD_REQUEST, "A mandate body is required")
        relay(upstream.put(mandateUrl(grantId), party.toString(), objectMapper.writeValueAsString(request)))
    }

    @DELETE
    @Path("/spending-mandate")
    @Authorize(action = "customer.mcp-connect.mandate.write")
    @Blocking
    fun deleteMandate(
        @PathParam("grantId") grantId: UUID,
        @HeaderParam(SCA_CHALLENGE_HEADER) scaChallengeId: UUID?,
    ): Response = withCustomer { party ->
        val headers = scaChallengeId?.let { mapOf(SCA_CHALLENGE_HEADER to it.toString()) }.orEmpty()
        relay(upstream.deleteWithHeaders(mandateUrl(grantId), party.toString(), headers))
    }

    @PUT
    @Path("/validity")
    @Authorize(action = "customer.mcp-connect.mandate.write")
    @Blocking
    fun shortenValidity(@PathParam("grantId") grantId: UUID, body: ValidityRequest?): Response = withCustomer { party ->
        val validTo = body?.validTo ?: return@withCustomer problem(Response.Status.BAD_REQUEST, "validTo is required")
        val url = "$delegationServiceUrl$UPSTREAM/$grantId/validity"
        relay(upstream.put(url, party.toString(), objectMapper.writeValueAsString(ValidityRequest(validTo))))
    }

    /** The closed set of fields the store accepts; anything else in the client's JSON is dropped. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class MandateRequest(
        val currency: String? = null,
        val maxPerPayment: BigDecimal? = null,
        val maxPerPeriod: BigDecimal? = null,
        val periodDays: Int? = null,
        val payeePolicy: String? = null,
        val listedPayeeIbans: List<String>? = null,
        val expiresAt: OffsetDateTime? = null,
        val scaChallengeId: UUID? = null,
    )

    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class ValidityRequest(val validTo: OffsetDateTime? = null)

    private fun mandateUrl(grantId: UUID) = "$delegationServiceUrl$UPSTREAM/$grantId/spending-mandate"

    private fun withCustomer(call: (UUID) -> Response): Response {
        val response = when {
            !mcpConnectEnabled -> problem(Response.Status.NOT_FOUND, "MCP connect is unavailable")
            !isPersonalAppSession() -> problem(Response.Status.FORBIDDEN, APP_ONLY)
            else -> tokenParty()?.let(call) ?: problem(Response.Status.FORBIDDEN, APP_ONLY)
        }
        return Response.fromResponse(response).header("Cache-Control", "no-store").build()
    }

    /**
     * The first-party app's own login (azp, edge audience, no `act`), and never while acting for a
     * company: a mandate is the human's own control (ADR-0284).
     */
    private fun isPersonalAppSession(): Boolean {
        val actingFor = this::requestHeaders.isInitialized &&
            !requestHeaders.getHeaderString(CustomerEdgeResource.ACTING_FOR_HEADER).isNullOrBlank()
        return !actingFor &&
            jwt.getClaim<Any?>("azp") == APP_CLIENT_ID &&
            !jwt.containsClaim("act") &&
            jwt.audience?.contains(EDGE_AUDIENCE) == true
    }

    /**
     * The party is the explicit `party_id` claim only. `sub` is the identity provider's user id,
     * and nothing guarantees it equals the party id, so a token without the claim is refused
     * (fail closed) rather than resolved through the subject fallback other routes use.
     */
    private fun tokenParty(): UUID? {
        val claimed = jwt.getClaim<String>("party_id")?.takeIf { it.isNotBlank() } ?: return null
        val human = runCatching { UUID.fromString(claimed) }.getOrNull() ?: return null
        return partyMergeResolver.resolve(human)
    }

    /**
     * The store's answer for a decision the customer can act on (its problem body says which rule
     * and is free of other customers' data) passes through; anything else is an outage to the app.
     */
    private fun relay(response: Response): Response = when (response.status) {
        in RELAYED -> Response.status(response.status).entity(response.entity).type(MediaType.APPLICATION_JSON).build()
        else -> problem(Response.Status.SERVICE_UNAVAILABLE, "Assistant limits are temporarily unavailable")
    }

    private fun problem(status: Response.Status, message: String): Response =
        Response.status(status).entity(mapOf("error" to message)).type(MediaType.APPLICATION_JSON).build()

    private companion object {
        const val UPSTREAM = "/api/v1/delegations/mcp/grants"
        const val SCA_CHALLENGE_HEADER = "X-SCA-Challenge-Id"
        const val APP_CLIENT_ID = "openbank-app"
        const val EDGE_AUDIENCE = "openbank-edge"
        const val APP_ONLY = "Assistant limits can only be changed from the bank app"
        val RELAYED = setOf(200, 204, 400, 403, 404, 409, 422)
    }
}
