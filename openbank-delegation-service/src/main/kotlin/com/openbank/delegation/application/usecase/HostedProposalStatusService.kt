// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.`in`.ResolveMcpClientGrantUseCase
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalNotFoundException
import com.openbank.delegation.domain.model.PaymentProposalStatus
import jakarta.enterprise.context.ApplicationScoped
import java.time.OffsetDateTime
import java.util.UUID

/** Read projection only. It never uses the app's grant-reconciliation path. */
@ApplicationScoped
class HostedProposalStatusService(
    private val proposals: PaymentProposalRepository,
    private val mcpGrants: ResolveMcpClientGrantUseCase,
) {
    suspend fun get(id: UUID, partyId: UUID, clientId: String, connectionId: UUID): HostedProposalStatus {
        val proposal = proposals.findById(id)
            ?.takeIf { it.partyId == partyId && it.mcpClientId == clientId }
            ?: throw PaymentProposalNotFoundException()
        val grants = mcpGrants.resolveHostedConnection(partyId, clientId, connectionId)
        if (grants.none { it.matchesHostedProposal(proposal) }) {
            throw PaymentProposalNotFoundException()
        }
        val status = proposal.effectiveStatus(OffsetDateTime.now())
        return HostedProposalStatus(proposal.id, status, proposal.expiresAt)
    }
}

data class HostedProposalStatus(val proposalId: UUID, val status: PaymentProposalStatus, val expiresAt: OffsetDateTime)

private fun DelegationGrant.matchesHostedProposal(proposal: PaymentProposal): Boolean = id == proposal.grantId &&
    resourceType == DelegationResourceType.ACCOUNT &&
    resourceId == proposal.payload.debtorAccountId &&
    hasCapability(DelegationCapability.ACCOUNT_PROPOSE_PAYMENT)
