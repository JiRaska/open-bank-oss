// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.infrastructure.rest

import com.openbank.audit.application.AdminElevationAnchorService
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag

@Path("/api/v1/audit/producer-watermarks")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Audit")
class ProducerWatermarkResource {
    @Inject lateinit var producerAnchors: AdminElevationAnchorService

    @GET
    @Path("/{producer}")
    @RolesAllowed(Roles.API)
    @Authorize(action = "audit.producer.watermark.inspect", resource = "#producer")
    @Operation(summary = "Read a producer's monotonic audit-chain watermark (ADR-0406 D4)")
    suspend fun producerWatermark(@PathParam("producer") producer: String): Response =
        producerAnchors.head(producer)?.let { Response.ok(it).build() }
            ?: Response.status(Response.Status.NOT_FOUND)
                .entity("""{"error":"no watermark has been committed for this producer"}""")
                .type(MediaType.APPLICATION_JSON)
                .build()
}
