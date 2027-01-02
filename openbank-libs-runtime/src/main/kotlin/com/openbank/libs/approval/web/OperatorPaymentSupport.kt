// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken

enum class PaymentProposalState { PENDING, REJECTED, AWAITING_SIGNATURE }

/** A disposition is not an executable payment. Never mirror ApprovalStatus.APPROVED as a paid order. */
data class PaymentProposalReceipt(
    val approvalId: String,
    val action: String,
    val state: PaymentProposalState,
    val orderDigest: String,
    val released: Boolean = false,
)

private const val PROPOSAL_TTL_SECONDS = 900L

private fun staff(identity: SecurityIdentity) = StaffIdentities.from(identity.principal as? JsonWebToken).also {
    val knownAccount = it.account.isNotBlank() && it.account.lowercase() !in setOf("anonymous", "unknown")
    val identified = it.person != null && knownAccount
    if (!ServiceAccountIdentity.isHumanStaff(identity) || !it.strongAuth || !identified) {
        throw ForbiddenException("verified staff person and strong authentication required")
    }
}

/**
 * Payment services own the typed input. The approval store holds its exact binding, never payee
 * details. The checker has to supply the same complete order from an independent review.
 * This boundary owns no payment port, settlement adapter, signer, or approval-consumption method.
 */
class OperatorPaymentSupport(
    private val store: ApprovalStore,
    private val mapper: ObjectMapper,
    private val action: String,
) {
    init {
        require(action.startsWith("operator.")) { "Only isolated operator actions may be parked" }
    }

    private fun digest(order: Any) = RequestFingerprints.of(mapper, "POST", "/operator-proposals/$action/v1", order)

    suspend fun propose(identity: SecurityIdentity, order: Any): PaymentProposalReceipt {
        val maker = staff(identity)
        val fingerprint = digest(order)
        val draft = store.createByPerson(
            action = action,
            resourceId = null,
            makerId = maker.account,
            makerPersonId = maker.person,
            ttlSeconds = PROPOSAL_TTL_SECONDS,
            binding = ApprovalRequestBinding(fingerprint, "Unsigned staff proposal. Verify the complete order."),
            makerActorKind = MakerActorKind.HUMAN,
        )
        check(draft.action == action && draft.status == ApprovalStatus.PENDING)
        check(draft.requestFingerprint == fingerprint)
        check(draft.makerPersonId == maker.person && draft.makerId == maker.account)
        return PaymentProposalReceipt(draft.id, action, PaymentProposalState.PENDING, fingerprint)
    }

    private suspend fun original(id: String) =
        store.find(id)?.takeIf { it.action == action } ?: throw NotFoundException()

    private fun disposition(approve: Boolean?) = approve ?: throw BadRequestException("approve is required")

    private suspend fun pending(id: String, identity: SecurityIdentity): PendingApproval {
        val checker = staff(identity)
        val row = original(id)
        val makerPerson = row.makerPersonId?.trim()?.takeIf(String::isNotBlank)
        val sameAccount = row.makerId.trim().equals(checker.account.trim(), ignoreCase = true)
        val samePerson = makerPerson == null || makerPerson.equals(checker.person, ignoreCase = true)
        val verified = row.makerActorKind == MakerActorKind.HUMAN && row.makerId.isNotBlank()
        if (!verified || sameAccount || samePerson) {
            throw ForbiddenException("a different verified person is required")
        }
        val live = row.status == ApprovalStatus.PENDING && row.decidedBy == null
        if (!live || row.requestFingerprint?.matches(HASH) != true) {
            throw WebApplicationException(Response.Status.CONFLICT)
        }
        return row
    }

    suspend fun inspect(identity: SecurityIdentity, id: String): PaymentProposalReceipt {
        val row = pending(id, identity)
        val binding = checkNotNull(row.requestFingerprint)
        return PaymentProposalReceipt(row.id, action, PaymentProposalState.PENDING, binding)
    }

    suspend fun decide(identity: SecurityIdentity, id: String, order: Any, approve: Boolean?): PaymentProposalReceipt {
        val decision = disposition(approve)
        val row = pending(id, identity)
        val binding = digest(order)
        if (row.requestFingerprint != binding) throw WebApplicationException(Response.Status.CONFLICT)
        val checker = staff(identity)
        val saved = store.decideByPerson(id, checker.account, checker.person, decision) ?: throw NotFoundException()
        check(saved.status == if (decision) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED)
        check(saved.id == id && saved.decidedBy == checker.account && saved.requestFingerprint == binding)
        val disposition = if (decision) PaymentProposalState.AWAITING_SIGNATURE else PaymentProposalState.REJECTED
        return PaymentProposalReceipt(id, action, disposition, binding)
    }

    private companion object {
        val HASH = Regex("[0-9a-f]{64}")
    }
}
