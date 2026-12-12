// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.infrastructure.rest

import com.openbank.agent.application.port.`in`.EmitSecurityFindingUseCase
import com.openbank.agent.application.port.`in`.RouteApprovedFindingUseCase
import com.openbank.agent.domain.proposal.FindingExposure
import com.openbank.agent.domain.proposal.FindingSeverity
import com.openbank.agent.domain.proposal.RouteOutcome
import com.openbank.agent.domain.proposal.SecurityFinding
import io.quarkus.security.identity.SecurityIdentity
import io.smallrye.common.annotation.Blocking
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.slf4j.MDC
import java.util.UUID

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

    @Inject lateinit var identity: SecurityIdentity

    @Inject lateinit var routing: RouteApprovedFindingUseCase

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
        // The authenticated emitter is recorded so it cannot later approve its own finding.
        val emittedBy = identity.principal?.name?.takeIf { it.isNotBlank() }
            ?: return Response.status(Response.Status.FORBIDDEN)
                .entity(mapOf("error" to "authenticated principal required")).build()
        val finding = SecurityFinding(
            findingId = body.findingId,
            title = body.title,
            rationale = body.rationale,
            exposure = FindingExposure.parse(body.exposure),
            severity = FindingSeverity.parse(body.severity),
            reproducingTest = body.reproducingTest,
        )
        val proposal = emitter.emit(finding, MDC.get("correlationId"), emittedBy)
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

    /**
     * Hand an ACCEPTED finding to the ADR-0404 router (fires a `repository_dispatch`). Call it after
     * a human has accepted the proposal on `/api/v1/proposals/{id}/decision`. Fail-closed: when
     * routing is not configured, nothing is dispatched and 503 is returned — never a public channel.
     * Does not touch the disposition path.
     */
    @POST
    @Path("/{proposalId}/route")
    @Consumes(MediaType.WILDCARD) // no request body; do not require a JSON content-type (would 415 pre-auth)
    @Blocking
    fun route(@PathParam("proposalId") proposalId: String): Response {
        val uuid = runCatching { UUID.fromString(proposalId) }.getOrNull()
            ?: return Response.status(Response.Status.BAD_REQUEST).entity(mapOf("error" to "invalid id")).build()
        return when (routing.route(uuid)) {
            RouteOutcome.ROUTED ->
                Response.ok(mapOf("status" to "routed")).build()
            RouteOutcome.ALREADY_ROUTED ->
                Response.status(Response.Status.CONFLICT)
                    .entity(mapOf("error" to "finding already routed")).build()
            RouteOutcome.NOT_FOUND ->
                Response.status(Response.Status.NOT_FOUND).entity(mapOf("error" to "proposal not found")).build()
            RouteOutcome.NOT_A_FINDING ->
                Response.status(Response.Status.CONFLICT)
                    .entity(mapOf("error" to "not a security-finding proposal")).build()
            RouteOutcome.NOT_APPROVED ->
                Response.status(Response.Status.CONFLICT)
                    .entity(mapOf("error" to "proposal is not APPROVED")).build()
            RouteOutcome.NOT_CONFIGURED ->
                Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(mapOf("error" to "red-team routing not configured; nothing dispatched")).build()
        }
    }
}
