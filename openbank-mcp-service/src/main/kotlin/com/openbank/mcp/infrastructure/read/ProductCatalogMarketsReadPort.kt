// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.read

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.mcp.application.port.out.MarketsReadPort
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient

/**
 * product-catalog's passport-grant read surface. All three operations are reads downstream:
 * `GET /api/v2/passport-grants` (`catalog.passportGrant.list`), `GET /api/v2/passport-grants/{grantId}`
 * (`catalog.passportGrant.read`, resource=#grantId) and `POST /api/v2/passport-grants/simulate`
 * (`catalog.passportGrant.read`; a pure evaluation that persists nothing). There is no write operation on this interface, and none may be added.
 */
@RegisterRestClient(configKey = "product-catalog")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v2/passport-grants")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface PassportGrantClient {
    @GET
    @Suppress("LongParameterList")
    fun list(
        @QueryParam("hostCountry") hostCountry: String?,
        @QueryParam("mode") mode: String?,
        @QueryParam("offeringId") offeringId: String?,
        @QueryParam("state") state: String?,
        @QueryParam("after") after: String?,
        @QueryParam("limit") limit: String?,
    ): JsonNode

    @GET
    @Path("/{grantId}")
    fun get(@PathParam("grantId") grantId: String): JsonNode

    @POST
    @Path("/simulate")
    fun simulate(request: JsonNode): JsonNode
}

@ApplicationScoped
class ProductCatalogMarketsReadPort(@RestClient private val client: PassportGrantClient) : MarketsReadPort {
    override fun listGrants(filter: Map<String, String>): JsonNode = client.list(
        filter["hostCountry"],
        filter["mode"],
        filter["offeringId"],
        filter["state"],
        filter["after"],
        filter["limit"],
    )

    override fun getGrant(grantId: String): JsonNode = client.get(grantId)

    override fun simulateAdmission(request: JsonNode): JsonNode = client.simulate(request)
}
