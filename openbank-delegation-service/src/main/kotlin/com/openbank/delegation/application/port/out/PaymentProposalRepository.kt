// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.port.out

import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalActor
import java.time.OffsetDateTime
import java.util.UUID

/** What [PaymentProposalRepository.create] did. */
sealed interface ProposalCreateOutcome {
    data class Created(val proposal: PaymentProposal) : ProposalCreateOutcome

    /** An identical open proposal already exists (ADR-0383 D6 dedupe); nothing was written. */
    data class Deduplicated(val proposal: PaymentProposal) : ProposalCreateOutcome

    data class LimitReached(val reason: String) : ProposalCreateOutcome
}

data class ProposalLimits(
    val maxOpenPerParty: Int,
    val maxCreatedPerPartyPerDay: Int,
    /** ADR-0400 D6: refuse a proposal whose grant carries no spending mandate. */
    val mandateRequired: Boolean = false,
)

data class PaymentProposalStatusProjection(
    val grantId: UUID,
    val debtorAccountId: UUID,
    val status: PaymentProposalStatus,
    val expiresAt: OffsetDateTime,
)

/**
 * ADR-0400 D7: an approval and the mandate it was checked against, read in the same transaction
 * and stored on the proposal row with it. Both mandate fields are null when no mandate bound it.
 */
data class MandateCheckedApproval(
    val proposal: PaymentProposal,
    val checkedMandateId: UUID? = null,
    val checkedMandateRevision: Long? = null,
)

/**
 * Every write commits its lifecycle outbox event in the same transaction. Every transition is a
 * compare-and-set under a row lock: two concurrent approvals of one proposal produce one APPROVED.
 */
@Suppress("TooManyFunctions") // the one port of the proposal aggregate; each write keeps its outbox row with it
interface PaymentProposalRepository : PaymentProposalKillSwitch {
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

    /**
     * ADR-0384 D4 / ADR-0400 D2: take the client's shared lock, re-check suspension, then lock the
     * grant and proposal in that order. Re-evaluate the mandate against what is already approved
     * in the period, then apply [transition] with the hash-linked audit record attributed to [actor].
     * Refuses with MandateRefusedException; null when absent. The answer carries the mandate
     * revision the enforcer CHECKED inside that transaction, never a later read, so a concurrent
     * mandate edit cannot be stamped as the approval's evidence (ADR-0400 D7).
     */
    suspend fun approveWithinMandate(
        id: UUID,
        actor: ProposalActor,
        mandateRequired: Boolean,
        transition: (PaymentProposal) -> PaymentProposal,
    ): MandateCheckedApproval?

    /** ADR-0400 D7: the mandate id + revision stored by [approveWithinMandate]; null when the row is absent. */
    suspend fun checkedMandate(id: UUID): MandateCheckedApproval?

    /**
     * Lock the row, apply [transition], persist + outbox + hash-linked audit record attributed to
     * [actor]. Null when the row does not exist.
     */
    suspend fun transition(
        id: UUID,
        actor: ProposalActor,
        transition: (PaymentProposal) -> PaymentProposal,
    ): PaymentProposal?

    /**
     * Parties holding at least one PENDING proposal whose expiry has passed at [now], the party
     * with the longest-overdue proposal first, at most [limit]. Proposals in [skip] are ignored, so
     * a row that cannot be expired never keeps its party at the head of every sweep. A read.
     */
    suspend fun findPartiesWithDueExpiry(now: OffsetDateTime, limit: Int, skip: Set<UUID>): List<UUID>

    /** Ids of [partyId]'s PENDING proposals past expiry at [now], oldest first, at most [limit]; [skip] ignored. */
    suspend fun findDueIdsForParty(partyId: UUID, now: OffsetDateTime, limit: Int, skip: Set<UUID>): List<UUID>

    /**
     * Persist EXPIRED for ONE proposal, with its `PaymentProposalExpired` outbox row, in its own
     * transaction, so a row that fails (a malformed legacy row, a guard trigger) rolls back alone
     * and never takes its party's other rows with it. Lock order is the one [create] uses: the
     * per-party lock first, TRIED and never waited for ([ExpireOneOutcome.PartyBusy] when another
     * transaction holds it), then the row `FOR UPDATE SKIP LOCKED`. Idempotent: only a PENDING row
     * still past expiry moves ([ExpireOneOutcome.NotDue] otherwise, or when another transaction
     * holds the row). Throws when the row cannot be expired; nothing is written then.
     */
    suspend fun expireOne(partyId: UUID, id: UUID, now: OffsetDateTime): ExpireOneOutcome

    /**
     * REJECT every PENDING proposal made under [grantIds], with events, inside the CALLER's open
     * transaction (the grant's revoke/suspend write, or a connection revoke spanning several
     * grants), so a grant can never leave ACTIVE while a proposal made under it stays approvable.
     * One set-based call locks every row before the first audit-chain head write; never call it
     * once per grant in a loop.
     */
    fun rejectPendingForGrants(grantIds: Collection<UUID>, now: OffsetDateTime): io.smallrye.mutiny.Uni<Void>
}

/** What [PaymentProposalRepository.expireOne] did. */
sealed interface ExpireOneOutcome {
    data class Expired(val proposal: PaymentProposal) : ExpireOneOutcome

    /** Another transaction (a create, another replica's sweep) holds the party lock. */
    data object PartyBusy : ExpireOneOutcome

    /** No longer PENDING and due, or locked by another transaction this instant. */
    data object NotDue : ExpireOneOutcome
}

/** Deduplicates within the client and grant. Another client's identical proposal is its own record. */
fun List<PaymentProposal>.openDuplicateOf(candidate: PaymentProposal, now: OffsetDateTime): PaymentProposal? =
    firstOrNull {
        it.isOpen(now) &&
            it.mcpClientId == candidate.mcpClientId &&
            it.grantId == candidate.grantId &&
            it.payload.sameInstructionAs(candidate.payload)
    }

/** ADR-0384 D4: the kill-switch half of the proposal port, split out to keep each interface small. */
interface PaymentProposalKillSwitch {
    /**
     * The same kill-switch check without a write, for an APPROVED retry: in one transaction, take the
     * proposal's client lock SHARED and throw PaymentProposalClientSuspendedException if the client is
     * suspended. Lock order: client lock only (no proposal row is locked).
     */
    suspend fun requireClientActive(id: UUID)
}
