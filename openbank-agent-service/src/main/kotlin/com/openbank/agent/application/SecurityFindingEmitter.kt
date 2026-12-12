// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application

import com.openbank.agent.application.port.`in`.CreateProposalUseCase
import com.openbank.agent.application.port.`in`.EmitSecurityFindingUseCase
import com.openbank.agent.domain.proposal.AgentProposal
import com.openbank.agent.domain.proposal.RoutingChannel
import com.openbank.agent.domain.proposal.SecurityFinding
import jakarta.enterprise.context.ApplicationScoped

/**
 * Emits a confirmed red-team finding as a `security-finding` proposal (ADR-0404). The producer end
 * of the git-native pipeline: it depends only on [CreateProposalUseCase] (never on the decide/
 * approve path), so it is structurally incapable of disposing its own finding.
 *
 * The proposal carries the finding on `metadata` — the same convention the catalog-review producer
 * uses — under keys the ADR-0404 router workflow and the enforced `redteam-finding-routing` gate
 * both read. The fail-closed channel is resolved HERE, in the domain value, so a malformed or
 * unclassified exposure can never record the public channel.
 */
@ApplicationScoped
class SecurityFindingEmitter(private val proposals: CreateProposalUseCase) : EmitSecurityFindingUseCase {

    override fun emit(finding: SecurityFinding, correlationId: String?, emittedBy: String): AgentProposal {
        require(emittedBy.isNotBlank()) { "emitting principal required" }
        val channelHint = when (finding.channel) {
            RoutingChannel.PUBLIC_ISSUE -> "public_issue"
            RoutingChannel.PRIVATE_ADVISORY -> "private_advisory"
        }
        val metadata = buildMap {
            put("kind", PROPOSAL_KIND)
            put("finding_id", finding.findingId)
            put("exposure", finding.exposure.name.lowercase())
            put("severity", finding.severity.name.lowercase())
            put("routing_channel", channelHint)
            put(EMITTED_BY, emittedBy)
            finding.reproducingTest?.takeIf { it.isNotBlank() }?.let { put("reproducing_test", it) }
        }
        val suggestedAction = when (finding.channel) {
            RoutingChannel.PUBLIC_ISSUE ->
                "On accept, route to a public GitHub issue (mitigated class); closure needs a reproducing test + deploy-proof."
            RoutingChannel.PRIVATE_ADVISORY ->
                "On accept, route to a PRIVATE Security Advisory (exploitable/unclassified); never a public issue."
        }
        return proposals.create(
            title = finding.title,
            rationale = finding.rationale,
            suggestedAction = suggestedAction,
            proposedBy = PRODUCER_IDENTITY,
            modelId = null,
            correlationId = correlationId,
            metadata = metadata,
        )
    }

    companion object {
        /** The `metadata["kind"]` discriminator for a red-team finding (ADR-0404). */
        const val PROPOSAL_KIND = "security-finding"

        /** `proposed_by` — matches the `redteam-router` charter id in agents.yaml. */
        const val PRODUCER_IDENTITY = "redteam-router"

        /**
         * `metadata` key holding the authenticated human who emitted the finding. `proposed_by` is
         * the constant producer identity, so on its own it can never differ from nobody: this key is
         * what lets [ProposalService.decide] enforce segregation of duties on a finding.
         */
        const val EMITTED_BY = "emitted_by"
    }
}
