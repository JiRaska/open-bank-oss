// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.webauthn.nativeMcpAppOwner
import com.openbank.libs.authz.Authorize
import io.smallrye.common.annotation.Blocking
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.Optional
import java.util.UUID

/** An active mandate alone grants no access to the seller's financing. No production grant is installed. */
fun interface FactoringReadEntitlement {
    fun permitsRead(actor: UUID, business: UUID): Boolean
}

@Path("/customer/v1/business/factoring/receivables")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_CUSTOMER")
class CustomerFactoringResource(
    private val jwt: JsonWebToken,
    private val merges: PartyMergeResolver,
    private val profiles: ActingForResolver,
    private val entitlement: Instance<FactoringReadEntitlement>,
    private val upstream: UpstreamClient,
    private val mapper: ObjectMapper,
    @ConfigProperty(name = "openbank.edge.factoring-service-url")
    private val serviceUrl: Optional<String>,
) {
    @GET
    @Blocking
    @Authorize(action = "customer.business.factoring.read", resource = "")
    fun receivables(
        @HeaderParam("X-Acting-For") actingFor: List<String>?,
        @QueryParam("offset") offsets: List<String>?,
    ): Response {
        val offset = offsetOf(offsets)
        return project(read(actingFor, "", mapOf("offset" to offset.toString())), offset)
    }

    @GET
    @Path("/{id}/estimate")
    @Blocking
    @Authorize(action = "customer.business.factoring.read", resource = "")
    fun estimate(@HeaderParam("X-Acting-For") actingFor: List<String>?, @PathParam("id") id: String): Response {
        if (!INVOICE_ID.matches(id)) throw NotFoundException()
        return project(read(actingFor, "/$id/estimate"), null)
    }

    private fun read(actingFor: List<String>?, suffix: String, query: Map<String, String> = emptyMap()): Response {
        val business = uuid(actingFor?.singleOrNull()) ?: throw ForbiddenException()
        val actor = verifiedActor(business)
        if (!entitlement.isResolvable || !entitlement.get().permitsRead(actor, business)) {
            throw ForbiddenException()
        }
        verifyMandate(actor, business)
        val base = serviceUrl.orElseThrow { ForbiddenException() }
        return upstream.getToServiceWithHeaders(
            base,
            "/api/v1/factoring/customer/receivables$suffix",
            query,
            business.toString(),
            mapOf("X-Factoring-Actor-Id" to actor.toString()),
        )
    }

    private fun verifiedActor(business: UUID): UUID {
        val human = nativeMcpAppOwner(jwt, actingFor = null)?.partyId?.takeUnless { it == business }
            ?: throw ForbiddenException()
        return merges.resolveVerified(human)?.takeUnless { it == business } ?: throw ForbiddenException()
    }

    private fun verifyMandate(actor: UUID, business: UUID) {
        // Re-read the current mandate even if an earlier profile switch populated the resolver cache.
        val active = profiles.profilesOf(actor).any {
            it["partyId"] == business && it["status"] == "ACTIVE" && it["partyType"] in BUSINESS_TYPES
        }
        if (!active) throw ForbiddenException()
        profiles.resolve(actor, business.toString())
    }

    private fun project(result: Response, offset: Int?): Response {
        val status = when (result.status) {
            Response.Status.OK.statusCode -> Response.Status.OK

            Response.Status.FORBIDDEN.statusCode -> Response.Status.FORBIDDEN

            Response.Status.NOT_FOUND.statusCode ->
                if (offset == null) Response.Status.NOT_FOUND else Response.Status.BAD_GATEWAY

            else -> Response.Status.BAD_GATEWAY
        }
        val response = Response.status(status).header("Cache-Control", "private, no-store")
        if (status != Response.Status.OK) return response.build()
        val page = runCatching { mapper.readTree(result.entity as? String ?: return@runCatching null) }.getOrNull()
        return if (offset == null) {
            CustomerFactoringProjection.price(page, response)
        } else {
            CustomerFactoringProjection.list(page, offset, response)
        }
    }

    private fun offsetOf(offsets: List<String>?): Int {
        val offset = if (offsets.isNullOrEmpty()) {
            0
        } else {
            offsets.singleOrNull()?.toIntOrNull()
                ?: throw BadRequestException("Invalid offset")
        }
        if (offset !in 0..CustomerFactoringProjection.MAX_OFFSET) throw BadRequestException("Invalid offset")
        return offset
    }

    private fun uuid(raw: String?): UUID? = raw?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?.takeIf { it.toString().equals(raw, ignoreCase = true) }

    private companion object {
        val INVOICE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,35}")
        val BUSINESS_TYPES = setOf("COMPANY", "SOLE_TRADER")
    }
}
