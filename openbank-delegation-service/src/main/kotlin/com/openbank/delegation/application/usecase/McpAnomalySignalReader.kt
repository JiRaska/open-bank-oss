// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.McpProposalActivityPort
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.McpAnomalySignals
import com.openbank.delegation.domain.model.PaymentProposal
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.OffsetDateTime

/**
 * Gathers the anomaly signals for one proposal from delegation-service's OWN rows only.
 * Windows and bounds (stated in docs/09-mcp-proposal-fraud-and-auto-pause.en.md):
 *  - proposals on this grant in the last hour (index range);
 *  - distinct DPoP keys on this party's MCP grants for this client created in the last 24 h (one
 *    COUNT(DISTINCT) over an index range, no grant is loaded);
 *  - proposals in the last 24 h (newest [MAX_RECENT] at most) to a creditor this party never
 *    proposed to before the 24 h window — history probe exact at any age (index point lookup).
 */
@ApplicationScoped
class McpAnomalySignalReader(
    private val grants: DelegationRepository,
    private val activity: McpProposalActivityPort,
    private val clock: Clock,
) {
    suspend fun read(proposal: PaymentProposal): Pair<DelegationGrant, McpAnomalySignals>? {
        val now = OffsetDateTime.now(clock)
        val grant = grants.findById(proposal.grantId) ?: return null
        val dayAgo = now.minusDays(1)
        val keys = activity.distinctKeysForClientSince(proposal.partyId, proposal.mcpClientId, dayAgo)
        return grant to McpAnomalySignals(
            proposalsByGrantLastHour = activity.countForGrantSince(grant.id, now.minusHours(1)),
            distinctKeysForClientLast24h = keys,
            newPayeeProposalsLast24h = activity.newPayeeProposalsSince(proposal.partyId, dayAgo, MAX_RECENT),
        )
    }

    companion object {
        const val MAX_RECENT = 200
    }
}
