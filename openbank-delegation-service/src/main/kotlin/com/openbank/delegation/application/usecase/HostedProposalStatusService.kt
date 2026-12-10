// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.`in`.ResolveMcpClientGrantUseCase
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationResourceType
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
    suspend fun get(
        id: UUID,
        partyId: UUID,
        clientId: String,
        connectionId: UUID,
        keyThumbprint: String? = null,
    ): HostedProposalStatus {
        val grants = if (keyThumbprint == null) {
            mcpGrants.resolveHostedConnection(partyId, clientId, connectionId)
        } else {
            mcpGrants.resolveForConnection(partyId, clientId, keyThumbprint, connectionId)
        }
            .filter {
                it.resourceType == DelegationResourceType.ACCOUNT &&
                    it.hasCapability(DelegationCapability.ACCOUNT_PROPOSE_PAYMENT)
            }
            .associate { it.id to it.resourceId }
        if (grants.isEmpty()) throw PaymentProposalNotFoundException()
        val proposal = proposals.findHostedStatus(id, partyId, clientId, grants.keys)
            ?.takeIf { grants[it.grantId] == it.debtorAccountId }
            ?: throw PaymentProposalNotFoundException()
        val status = proposal.status.effectiveAt(proposal.expiresAt, OffsetDateTime.now())
        return HostedProposalStatus(id, status, proposal.expiresAt)
    }
}

data class HostedProposalStatus(val proposalId: UUID, val status: PaymentProposalStatus, val expiresAt: OffsetDateTime)
