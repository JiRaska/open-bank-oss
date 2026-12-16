// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.client

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.agent.application.port.out.LendingOfficerReadPort
import com.openbank.libs.web.SyntheticTaintClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterClientHeaders
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

/** Delegated read: no service token and no lending mutation is available to this workflow. */
@RegisterRestClient(configKey = "lending-officer")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterClientHeaders(CallerBearerClientHeadersFactory::class)
@Path("/api/v1/lending/applications")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface LendingOfficerClient {
    @GET
    @Path("/{id}/officer-dossier")
    fun dossier(@PathParam("id") id: UUID): JsonNode
}

@ApplicationScoped
class LendingOfficerReader : LendingOfficerReadPort {
    @Inject @RestClient
    lateinit var client: LendingOfficerClient
    override fun dossier(applicationId: UUID): JsonNode {
        val result = client.dossier(applicationId)
        require(result["schemaVersion"]?.asInt() == 1) { "unsupported officer dossier schema" }
        require(result["applicationId"]?.asText() == applicationId.toString()) {
            "lending returned another application"
        }
        require(result["facts"]?.isArray == true && result["policy"]?.isObject == true) { "invalid officer dossier" }
        return result
    }
}
