// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.McpProposalActivityPort
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.McpAnomalySignals
import com.openbank.delegation.domain.model.PaymentProposal
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.OffsetDateTime

/**
 * Gathers the anomaly signals for one proposal from delegation-service's OWN rows only.
 * Windows and bounds (stated in docs/09-mcp-proposal-fraud-and-auto-pause.en.md):
 *  - proposals on this grant in the last hour (index range);
 *  - distinct DPoP keys on this party's grants for this client created in the last 24 h;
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
        val keysLastDay = grants.findByGrantorId(proposal.partyId)
            .filter {
                it.granteeType == DelegationGranteeType.MCP_CLIENT &&
                    it.granteeClientId == proposal.mcpClientId &&
                    it.createdAt.isAfter(now.minusDays(1))
            }
            .mapNotNull { it.granteeKeyThumbprint }
            .toSet().size
        return grant to McpAnomalySignals(
            proposalsByGrantLastHour = activity.countForGrantSince(grant.id, now.minusHours(1)),
            distinctKeysForClientLast24h = keysLastDay,
            newPayeeProposalsLast24h = activity.newPayeeProposalsSince(proposal.partyId, now.minusDays(1), MAX_RECENT),
        )
    }

    companion object {
        const val MAX_RECENT = 200
    }
}
