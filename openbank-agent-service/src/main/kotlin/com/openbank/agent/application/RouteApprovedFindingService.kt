// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application

import com.openbank.agent.application.port.`in`.ProposalQueries
import com.openbank.agent.application.port.`in`.RouteApprovedFindingUseCase
import com.openbank.agent.application.port.out.RedteamFindingRouterPort
import com.openbank.agent.domain.proposal.FindingExposure
import com.openbank.agent.domain.proposal.FindingSeverity
import com.openbank.agent.domain.proposal.ProposalState
import com.openbank.agent.domain.proposal.RouteOutcome
import com.openbank.agent.domain.proposal.RoutedFinding
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Routes an ACCEPTED `security-finding` proposal git-native (ADR-0404). Reads the HITL queue
 * through [ProposalQueries] and fires the hand-off through [RedteamFindingRouterPort]; it does not
 * decide anything and never calls the disposition path. The guards run in a fixed order so the
 * caller gets the most specific reason: not found, not a finding, not yet accepted, then route.
 *
 * Exposure is re-parsed from the stored metadata fail-closed, so even a tampered `exposure` value
 * can only ever route a finding to the PRIVATE channel, never downgrade it to public.
 */
@ApplicationScoped
class RouteApprovedFindingService(
    private val proposals: ProposalQueries,
    private val router: RedteamFindingRouterPort,
) : RouteApprovedFindingUseCase {

    override fun route(proposalId: UUID): RouteOutcome {
        val proposal = proposals.get(proposalId) ?: return RouteOutcome.NOT_FOUND
        if (proposal.metadata["kind"] != SecurityFindingEmitter.PROPOSAL_KIND) return RouteOutcome.NOT_A_FINDING
        if (proposal.state != ProposalState.APPROVED) return RouteOutcome.NOT_APPROVED

        val finding = RoutedFinding(
            findingId = proposal.metadata["finding_id"]?.takeIf { it.isNotBlank() } ?: proposal.id.toString(),
            title = proposal.title,
            exposure = FindingExposure.parse(proposal.metadata["exposure"]),
            severity = FindingSeverity.parse(proposal.metadata["severity"]),
            reproducingTest = proposal.metadata["reproducing_test"]?.takeIf { it.isNotBlank() },
            proposalId = proposal.id.toString(),
        )
        return if (router.dispatch(finding)) RouteOutcome.ROUTED else RouteOutcome.NOT_CONFIGURED
    }
}
