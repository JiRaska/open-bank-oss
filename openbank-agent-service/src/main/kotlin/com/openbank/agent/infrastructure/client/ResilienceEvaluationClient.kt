// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.client

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.web.SyntheticTaintClientFilter
import jakarta.enterprise.context.ApplicationScoped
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

/** The upstream service authorizes the caller against the complete scope. */
@RegisterRestClient(configKey = "resilience-evaluation")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterClientHeaders(CallerBearerClientHeadersFactory::class)
@Path("/api/v1/entities/{entityId}/establishments/{establishmentId}/arrangements/{arrangementId}")
@Produces(MediaType.APPLICATION_JSON)
interface ResilienceEvaluationClient {
    @GET
    @Path("/regime-evaluations/{evaluationId}")
    fun evaluation(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("evaluationId") evaluationId: UUID,
    ): JsonNode
}

@ApplicationScoped
class ResilienceEvaluationReader(@RestClient private val client: ResilienceEvaluationClient) {
    fun read(entityId: String, establishmentId: String, arrangementId: String, evaluationId: UUID): JsonNode {
        val result = client.evaluation(entityId, establishmentId, arrangementId, evaluationId)
        require(result["id"]?.asText() == evaluationId.toString()) { "evaluation id mismatch" }
        val scope = result["scope"]
        require(
            scope?.get("entityId")?.asText() == entityId &&
                scope["establishmentId"]?.asText() == establishmentId &&
                scope["arrangementId"]?.asText() == arrangementId,
        ) { "evaluation scope mismatch" }
        require(result["outcomes"]?.isArray == true && result["snapshotId"]?.isTextual == true) {
            "invalid evaluation"
        }
        return result
    }
}
