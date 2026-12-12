// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application

import com.openbank.agent.application.port.`in`.ProposalQueries
import com.openbank.agent.application.port.`in`.RouteApprovedFindingUseCase
import com.openbank.agent.application.port.out.AgentProposalRepository
import com.openbank.agent.application.port.out.RedteamFindingRouterPort
import com.openbank.agent.domain.proposal.FindingExposure
import com.openbank.agent.domain.proposal.FindingSeverity
import com.openbank.agent.domain.proposal.ProposalState
import com.openbank.agent.domain.proposal.RouteOutcome
import com.openbank.agent.domain.proposal.RoutedFinding
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Routes an ACCEPTED `security-finding` proposal git-native (ADR-0404). Reads the HITL queue
 * through [ProposalQueries] and fires the hand-off through [RedteamFindingRouterPort]; it does not
 * decide anything and never calls the disposition path. The guards run in a fixed order so the
 * caller gets the most specific reason: not found, not a finding, not yet accepted, then route.
 *
 * Routing is idempotent and race-free: claim, then dispatch, then record or release.
 *  1. [AgentProposalRepository.claimRouting] atomically stamps `metadata.routing_claimed_at` (one
 *     conditional statement, the `compareAndSetDecision` shape). A lost claim is
 *     [RouteOutcome.ALREADY_ROUTED] and nothing is dispatched, so concurrent calls dispatch once.
 *  2. On a successful dispatch `routed_at` is set and the claim is KEPT.
 *  3. On a failed, unconfigured or throwing dispatch the claim is removed (only if it is still ours),
 *     so a retry works.
 *  4. A claim older than [CLAIM_STALE_AFTER] is reclaimable, so a pod that crashed mid-dispatch cannot
 *     wedge the finding; the trade-off is that a dispatch slower than that window could be repeated.
 *
 *  * Exposure is re-parsed from the stored metadata fail-closed, so even a tampered `exposure` value
 * can only ever route a finding to the PRIVATE channel, never downgrade it to public.
 */
@ApplicationScoped
class RouteApprovedFindingService(
    private val proposals: ProposalQueries,
    private val router: RedteamFindingRouterPort,
    private val repository: AgentProposalRepository,
    private val clock: Clock,
) : RouteApprovedFindingUseCase {

    override fun route(proposalId: UUID): RouteOutcome {
        val proposal = proposals.get(proposalId) ?: return RouteOutcome.NOT_FOUND
        if (proposal.metadata["kind"] != SecurityFindingEmitter.PROPOSAL_KIND) return RouteOutcome.NOT_A_FINDING
        if (proposal.state != ProposalState.APPROVED) return RouteOutcome.NOT_APPROVED
        if (proposal.metadata.containsKey(ROUTED_AT)) return RouteOutcome.ALREADY_ROUTED

        val finding = RoutedFinding(
            findingId = proposal.metadata["finding_id"]?.takeIf { it.isNotBlank() } ?: proposal.id.toString(),
            exposure = FindingExposure.parse(proposal.metadata["exposure"]),
            severity = FindingSeverity.parse(proposal.metadata["severity"]),
            proposalId = proposal.id.toString(),
        )
        val claimedAt = clock.instant()
        if (!repository.claimRouting(proposal.id, claimedAt, claimedAt.minus(CLAIM_STALE_AFTER))) {
            return RouteOutcome.ALREADY_ROUTED
        }
        var dispatched = false
        try {
            dispatched = router.dispatch(finding)
        } finally {
            // Failed, unconfigured or throwing dispatch: drop our claim so a retry can proceed.
            if (!dispatched) repository.releaseRoutingClaim(proposal.id, claimedAt)
        }
        if (!dispatched) return RouteOutcome.NOT_CONFIGURED
        // The dispatch happened; if the marker write loses (claim reclaimed as stale meanwhile) the
        // other caller owns the record, but this call still routed.
        repository.markRouted(proposal.id, claimedAt, clock.instant())
        return RouteOutcome.ROUTED
    }

    companion object {
        /** `metadata` key stamped (ISO-8601 instant) once the finding has been dispatched. */
        const val ROUTED_AT = "routed_at"

        /** A routing claim older than this is treated as abandoned (crashed caller) and may be reclaimed. */
        val CLAIM_STALE_AFTER: Duration = Duration.ofMinutes(10)
    }
}
