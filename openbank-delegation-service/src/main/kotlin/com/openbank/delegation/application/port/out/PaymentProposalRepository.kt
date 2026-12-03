// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalStatus
import java.time.OffsetDateTime
import java.util.UUID

/** What [PaymentProposalRepository.create] did. */
sealed interface ProposalCreateOutcome {
    data class Created(val proposal: PaymentProposal) : ProposalCreateOutcome

    /** An identical open proposal already exists (ADR-0383 D6 dedupe); nothing was written. */
    data class Deduplicated(val proposal: PaymentProposal) : ProposalCreateOutcome

    data class LimitReached(val reason: String) : ProposalCreateOutcome
}

data class ProposalLimits(val maxOpenPerParty: Int, val maxCreatedPerPartyPerDay: Int)

data class PaymentProposalStatusProjection(
    val grantId: UUID,
    val debtorAccountId: UUID,
    val status: PaymentProposalStatus,
    val expiresAt: OffsetDateTime,
)

/**
 * Every write commits its lifecycle outbox event in the same transaction. Every transition is a
 * compare-and-set under a row lock: two concurrent approvals of one proposal produce one APPROVED.
 */
interface PaymentProposalRepository {
    /**
     * Under a per-party transaction lock: expire this party's stale PENDING rows, return an
     * identical open proposal if one exists, enforce [limits], otherwise insert [candidate].
     * [candidate] is built by the caller so the id is inside its payload hash before the row exists.
     */
    suspend fun create(candidate: PaymentProposal, limits: ProposalLimits, now: OffsetDateTime): ProposalCreateOutcome

    suspend fun findById(id: UUID): PaymentProposal?

    suspend fun findHostedStatus(
        id: UUID,
        partyId: UUID,
        clientId: String,
        grantIds: Set<UUID>,
    ): PaymentProposalStatusProjection?

    suspend fun findByParty(partyId: UUID, limit: Int): List<PaymentProposal>

    /** Lock the row, apply [transition], persist + outbox. Null when the row does not exist. */
    suspend fun transition(id: UUID, transition: (PaymentProposal) -> PaymentProposal): PaymentProposal?

    /**
     * The same kill-switch check without a write, for an APPROVED retry: in one transaction, take the
     * proposal's client lock SHARED and throw PaymentProposalClientSuspendedException if the client is
     * suspended. Lock order: client lock only (no proposal row is locked).
     */
    suspend fun requireClientActive(id: UUID)

    /**
     * ADR-0384 D4: [transition] under the kill switch. In one transaction: take the proposal's client
     * lock in SHARED mode (suspend takes the same key EXCLUSIVE), re-check the client's suspension,
     * then lock and move the row. A suspension committed first is seen; one in flight waits for this
     * transition to commit. Throws PaymentProposalClientSuspendedException, changing nothing, when
     * the client is suspended. Lock order today: client lock, then proposal row. When #18040 lands,
     * its grant lock goes between the two (client lock, grant lock, proposal row).
     * Operator paths: suspend takes the client lock, then the suspension row. Activation takes the
     * client lock, then the connect-request row; it reads the suspension in its NOT EXISTS predicate
     * without locking that row. Decide takes the approval row, then the client lock, then the
     * suspension row. No path takes a client lock after a proposal or suspension row, so these
     * orders cannot cycle.
     */
    suspend fun transitionWhileClientActive(
        id: UUID,
        transition: (PaymentProposal) -> PaymentProposal,
    ): PaymentProposal?

    /**
     * REJECT every PENDING proposal made under [grantId], with events, inside the CALLER's open
     * transaction (the grant's revoke/suspend write), so a grant can never leave ACTIVE while a
     * proposal made under it stays approvable.
     */
    fun rejectPendingForGrant(grantId: UUID, now: OffsetDateTime): io.smallrye.mutiny.Uni<Void>
}

/** A deduplication probe shared by the repository and its tests. */
/** Scoped to the same client and grant: another client's identical proposal is its own record. */
fun List<PaymentProposal>.openDuplicateOf(candidate: PaymentProposal, now: OffsetDateTime): PaymentProposal? =
    firstOrNull {
        it.isOpen(now) &&
            it.mcpClientId == candidate.mcpClientId &&
            it.grantId == candidate.grantId &&
            it.payload.sameInstructionAs(candidate.payload)
    }
