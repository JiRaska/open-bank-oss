// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.infrastructure.persistence.CustomerReceivablesQuery
import com.openbank.factoring.infrastructure.security.FactoringAuthorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.Authenticated
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.util.UUID

/**
 * Resolve business.factoring.read for this actor and business to the bank's verified seller key.
 * A staff-entered seller label is not a party identifier. No production binding is installed.
 */
fun interface FactoringReadMandate {
    fun authorizedFacility(actor: UUID, business: UUID): VerifiedSellerFacility?
}

data class VerifiedSellerFacility(val facilityId: String, val sellerId: String) {
    init {
        require(facilityId.isNotBlank() && sellerId.isNotBlank())
    }
}

@Path("/api/v1/factoring/customer/receivables")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
class CustomerReceivablesResource(
    private val identity: SecurityIdentity,
    private val customers: CustomerContextResolver,
    private val authority: Instance<FactoringReadMandate>,
    private val query: CustomerReceivablesQuery,
) {
    @GET
    @FactoringAuthorize("factoring.customerReceivables")
    fun list(
        @HeaderParam(CustomerContext.HEADER) parties: List<String>?,
        @HeaderParam("X-Factoring-Actor-Id") actors: List<String>?,
        @QueryParam("offset") offsets: List<String>?,
    ): Response {
        val business = customers.scope(uuid(parties.orEmpty())).requireCustomer()
        val facility = verifiedScope(business, actors)
        val offset = offsetOf(offsets)
        return Response.ok(query.page(facility.facilityId, facility.sellerId, offset))
            .header("Cache-Control", "private, no-store")
            .build()
    }

    @GET
    @Path("/{id}/estimate")
    @FactoringAuthorize("factoring.customerReceivables")
    fun estimate(
        @HeaderParam(CustomerContext.HEADER) parties: List<String>?,
        @HeaderParam("X-Factoring-Actor-Id") actors: List<String>?,
        @PathParam("id") id: String,
    ): Response {
        val business = customers.scope(uuid(parties.orEmpty())).requireCustomer()
        val facility = verifiedScope(business, actors)
        val estimate = query.estimate(facility.facilityId, facility.sellerId, id)
        val response = if (estimate == null) Response.status(Response.Status.NOT_FOUND) else Response.ok(estimate)
        return response.header("Cache-Control", "private, no-store").build()
    }

    private fun verifiedScope(business: UUID, actors: List<String>?): VerifiedSellerFacility {
        if (!ServiceAccountIdentity.isClient(identity, setOf("openbank-edge")) || !authority.isResolvable) {
            throw ForbiddenException()
        }
        val actor = uuid(actors.orEmpty())
        return verifiedFacility(actor, business)
    }

    private fun verifiedFacility(actor: UUID, business: UUID): VerifiedSellerFacility {
        if (actor == business) throw ForbiddenException()
        return authority.get().authorizedFacility(actor, business)
            ?: throw ForbiddenException()
    }

    private fun offsetOf(offsets: List<String>?): Int {
        val offset = if (offsets.isNullOrEmpty()) {
            0
        } else {
            offsets.singleOrNull()?.toIntOrNull()
                ?: throw BadRequestException("Invalid offset")
        }
        if (offset !in 0..CustomerReceivablesQuery.MAX_OFFSET) throw BadRequestException("Invalid offset")
        return offset
    }

    private fun uuid(values: List<String>): UUID {
        val raw = values.singleOrNull() ?: throw ForbiddenException()
        return runCatching { UUID.fromString(raw) }.getOrNull()?.takeIf { it.toString() == raw }
            ?: throw ForbiddenException()
    }
}
