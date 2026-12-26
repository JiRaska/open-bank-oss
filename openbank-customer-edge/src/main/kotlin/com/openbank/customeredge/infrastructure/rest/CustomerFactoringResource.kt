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
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.LocalDate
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
        val business = uuid(actingFor?.singleOrNull()) ?: throw ForbiddenException()
        val actor = verifiedActor(business)
        if (!entitlement.isResolvable || !entitlement.get().permitsRead(actor, business)) {
            throw ForbiddenException()
        }
        verifyMandate(actor, business)
        val base = serviceUrl.orElseThrow { ForbiddenException() }
        val result = upstream.getWithHeaders(
            "$base/api/v1/factoring/customer/receivables?offset=$offset",
            business.toString(),
            mapOf("X-Factoring-Actor-Id" to actor.toString()),
        )
        return project(result, offset)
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

    private fun project(result: Response, offset: Int): Response {
        val status = when (result.status) {
            Response.Status.OK.statusCode -> Response.Status.OK
            Response.Status.FORBIDDEN.statusCode -> Response.Status.FORBIDDEN
            else -> Response.Status.BAD_GATEWAY
        }
        val response = Response.status(status).header("Cache-Control", "private, no-store")
        if (status != Response.Status.OK) return response.build()
        val page = runCatching { mapper.readTree(result.entity as? String ?: return@runCatching null) }.getOrNull()
        val rows = page?.path("items")
        val more = page?.path("hasMore")
        if (rows == null || !rows.isArray || more?.isBoolean != true) {
            return Response.status(Response.Status.BAD_GATEWAY).build()
        }
        if (rows.size() > PAGE_SIZE) return Response.status(Response.Status.BAD_GATEWAY).build()
        // Project a fixed set of fields; upstream additions and error bodies stay internal.
        val items = rows.map { row ->
            val item = FIELDS.associateWith { key ->
                row.path(key).takeIf { it.isTextual }?.textValue()
                    ?: return Response.status(Response.Status.BAD_GATEWAY).build()
            }
            if (!valid(item)) return Response.status(Response.Status.BAD_GATEWAY).build()
            item
        }
        val hasMore = more.booleanValue() && offset <= MAX_OFFSET - PAGE_SIZE
        return response.entity(mapOf("items" to items, "hasMore" to hasMore)).build()
    }

    private fun valid(item: Map<String, String>): Boolean = item.getValue("currency") == "CZK" &&
        item.getValue("status") in PUBLIC_STATUSES &&
        MONEY.matches(item.getValue("originalValue")) &&
        MONEY.matches(item.getValue("fundedAmount")) &&
        item.values.none { it.isBlank() } &&
        runCatching { LocalDate.parse(item.getValue("dueDate")).toString() == item["dueDate"] }.getOrDefault(false)

    private fun offsetOf(offsets: List<String>?): Int {
        val offset = if (offsets.isNullOrEmpty()) {
            0
        } else {
            offsets.singleOrNull()?.toIntOrNull()
                ?: throw BadRequestException("Invalid offset")
        }
        if (offset !in 0..MAX_OFFSET) throw BadRequestException("Invalid offset")
        return offset
    }

    private fun uuid(raw: String?): UUID? = raw?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?.takeIf { it.toString().equals(raw, ignoreCase = true) }

    private companion object {
        const val PAGE_SIZE = 20
        const val MAX_OFFSET = 100_000
        val MONEY = Regex("[0-9]+[.][0-9]{2}")
        val PUBLIC_STATUSES = setOf(
            "SUBMITTED",
            "VERIFIED",
            "APPROVED",
            "FUNDING_PENDING",
            "FUNDED",
            "RECOURSE_PENDING",
            "RECOURSED",
            "SETTLED",
        )
        val BUSINESS_TYPES = setOf("COMPANY", "SOLE_TRADER")
        val FIELDS = listOf("id", "invoiceNumber", "dueDate", "originalValue", "fundedAmount", "status", "currency")
    }
}
