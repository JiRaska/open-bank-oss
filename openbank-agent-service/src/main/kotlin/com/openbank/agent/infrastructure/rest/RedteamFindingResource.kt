// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.infrastructure.rest

import com.openbank.agent.application.port.`in`.EmitSecurityFindingUseCase
import com.openbank.agent.domain.proposal.FindingExposure
import com.openbank.agent.domain.proposal.FindingSeverity
import com.openbank.agent.domain.proposal.SecurityFinding
import io.smallrye.common.annotation.Blocking
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.slf4j.MDC

/**
 * The red-team finding producer surface (ADR-0404). A confirmed finding is emitted here as a
 * `security-finding` proposal onto the HITL approval queue; a human then disposes it on
 * `/api/v1/proposals`, and the ADR-0404 router files the accepted finding git-native.
 *
 * Deliberately a SEPARATE resource from the decide path: emitting never touches the shared
 * disposition logic (ProposalService.decide), so this change does not alter the HITL approval
 * queue's money-path-adjacent decision path. Operator-authenticated like the rest of the surface.
 * @Blocking: the proposal store is imperative JDBC.
 */
@Path("/api/v1/redteam-findings")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
class RedteamFindingResource {

    @Inject lateinit var emitter: EmitSecurityFindingUseCase

    /**
     * [exposure] is parsed fail-closed (anything not `mitigated` becomes `exploitable`), so a
     * malformed value cannot downgrade a finding to the public channel.
     */
    data class EmitRequest(
        val findingId: String,
        val title: String,
        val rationale: String,
        val exposure: String,
        val severity: String? = null,
        val reproducingTest: String? = null,
    )

    data class EmitResponse(val proposalId: String, val state: String, val routingChannel: String)

    @POST
    @Blocking
    fun emit(body: EmitRequest): Response = try {
        val finding = SecurityFinding(
            findingId = body.findingId,
            title = body.title,
            rationale = body.rationale,
            exposure = FindingExposure.parse(body.exposure),
            severity = FindingSeverity.parse(body.severity),
            reproducingTest = body.reproducingTest,
        )
        val proposal = emitter.emit(finding, MDC.get("correlationId"))
        Response.status(Response.Status.CREATED)
            .entity(
                EmitResponse(
                    proposalId = proposal.id.toString(),
                    state = proposal.state.name,
                    routingChannel = finding.channel.name.lowercase(),
                ),
            )
            .build()
    } catch (e: IllegalArgumentException) {
        Response.status(Response.Status.BAD_REQUEST).entity(mapOf("error" to (e.message ?: "invalid finding"))).build()
    }
}
