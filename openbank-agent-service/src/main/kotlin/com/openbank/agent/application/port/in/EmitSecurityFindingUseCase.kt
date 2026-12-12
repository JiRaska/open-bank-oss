// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application.port.`in`

import com.openbank.agent.domain.proposal.AgentProposal
import com.openbank.agent.domain.proposal.SecurityFinding

/**
 * Inbound port: the red-team producer materialises a confirmed finding as a `security-finding`
 * proposal on the HITL approval queue (ADR-0404). Like [CreateProposalUseCase] it can only
 * PROPOSE — a human disposes it, and the ADR-0404 router files the accepted finding git-native.
 */
interface EmitSecurityFindingUseCase {
    /**
     * Returns the PROPOSED proposal. [correlationId] threads the red-team run through the audit.
     * [emittedBy] is the authenticated principal that emitted it; it is recorded in
     * `metadata["emitted_by"]` so the decision path can refuse that same principal as the approver.
     */
    fun emit(finding: SecurityFinding, correlationId: String?, emittedBy: String): AgentProposal
}
