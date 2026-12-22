// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.rest

import com.openbank.factoring.application.port.out.AiProposal
import com.openbank.factoring.application.port.out.AiProvenance
import com.openbank.factoring.application.port.out.FactoringAiPort
import com.openbank.factoring.infrastructure.security.FactoringAuthorize
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType

@ApplicationScoped
@RolesAllowed("ROLE_OPERATOR", "ROLE_CREDIT_RISK", "ROLE_ADMIN")
@Path("/api/v1/factoring/ai/intake-proposals")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
class FactoringAiResource @Inject constructor(private val ai: FactoringAiPort) {
    @POST
    @FactoringAuthorize
    fun propose(request: IntakeDocumentRequest): AiProposal {
        require(request.documentReference.isNotBlank()) { "Document reference is required" }
        return ai.proposeIntake(
            request.documentReference,
            AiProvenance("offline-none", "0", "not-computed-offline", "not-computed-offline", "factoring-intake-v1"),
        )
    }
}

data class IntakeDocumentRequest(val documentReference: String = "")
