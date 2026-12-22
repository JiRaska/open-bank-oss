// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.agent.infrastructure.client.ResilienceEvaluationReader
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.UUID

@Path("/agent/resilience/entities/{entityId}/establishments/{establishmentId}/arrangements/{arrangementId}")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_COMPLIANCE", "ROLE_RISK")
class ResilienceEvidenceResource(
    private val reader: ResilienceEvaluationReader,
    @ConfigProperty(name = "openbank.agent.resilience-evidence.enabled", defaultValue = "false")
    private val enabled: Boolean,
) {
    @GET
    @Path("/evaluations/{evaluationId}")
    fun evaluation(
        @PathParam("entityId") entityId: String,
        @PathParam("establishmentId") establishmentId: String,
        @PathParam("arrangementId") arrangementId: String,
        @PathParam("evaluationId") evaluationId: UUID,
    ): JsonNode {
        if (!enabled) throw NotFoundException()
        return reader.read(entityId, establishmentId, arrangementId, evaluationId)
    }
}
