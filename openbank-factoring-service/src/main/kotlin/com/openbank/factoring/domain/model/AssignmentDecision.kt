// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.model

import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.governance.StaffIdentity
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.UUID

/** Frozen by the bank, including the directory snapshot and the verified facility owner. */
internal data class AssignmentCase(
    val business: UUID,
    val facility: UUID,
    val request: UUID,
    val offer: UUID,
    val ceremony: UUID,
    val document: UUID,
    val authorityRevision: UUID,
    val partyEvidence: UUID,
    val evidenceVersion: Long,
    val originalSha256: String,
    val agreementBinding: String,
    val expiresAt: Instant,
) {
    init {
        val records = setOf(business, facility, request, offer, ceremony, document, authorityRevision, partyEvidence)
        require(records.size == RECORDS && UUID(0, 0) !in records && evidenceVersion >= 0)
        require(HASH.matches(originalSha256) && HASH.matches(agreementBinding) && originalSha256 != agreementBinding)
    }

    override fun toString() = "assignment-case"

    private companion object {
        const val RECORDS = 8
        val HASH = Regex("[0-9a-f]{64}")
    }
}

internal enum class AssignmentVote { ACCEPT, DECLINE }

/** The roster is evidence from the bank, never a set of names supplied by a maker. */
internal class AssignmentEvidence(
    val scope: AssignmentCase,
    signers: List<UUID>,
    val delegationRevision: UUID,
    val validUntil: Instant,
) {
    val signers: List<UUID> = Collections.unmodifiableList(signers.toList())

    init {
        require(this.signers.size in 1..MAX_SIGNERS && this.signers.distinct().size == this.signers.size)
        require(this.signers.none { it == scope.business || it == UUID(0, 0) })
        require(delegationRevision != UUID(0, 0) && validUntil <= scope.expiresAt)
    }

    fun sameAs(other: AssignmentEvidence): Boolean = scope == other.scope &&
        signers == other.signers &&
        delegationRevision == other.delegationRevision &&
        validUntil == other.validUntil

    override fun toString() = "retained-assignment-evidence"

    private companion object {
        const val MAX_SIGNERS = 16
    }
}

/** Funding and review submission are deliberately outside the scope of this product right. */
internal class AssignmentDecision private constructor(val review: Proposal<AssignmentEvidence>) {
    init {
        require(review.proposerPersonId != null && review.proposedBy.isNotBlank())
        val deadline = requireNotNull(review.expiresAt)
        require(review.proposedAt < deadline && deadline <= review.action.validUntil)
    }

    fun decide(
        vote: AssignmentVote,
        staff: StaffIdentity,
        at: Instant,
        current: AssignmentEvidence?,
    ): AssignmentDecision {
        val officer = staff.verifiedPerson()
        require(officer.account != review.proposedBy && at >= review.proposedAt)
        val conflict = review.action.signers.map(UUID::toString).toSet()
        val decided = when (vote) {
            AssignmentVote.ACCEPT -> {
                require(current != null && review.action.sameAs(current) && at < current.validUntil)
                review.approveBy(officer, at, "ASSIGNMENT_CONFIRMED", conflict).markExecuted(at)
            }

            AssignmentVote.DECLINE -> review.rejectBy(officer, at, "ASSIGNMENT_REFUSED", conflict)
        }
        return AssignmentDecision(decided)
    }

    fun retained(at: Instant, current: AssignmentEvidence): Boolean {
        val approvedAt = review.executedAt ?: return false
        val reviewer = review.decidedByPersonId ?: return false
        val maker = review.proposerPersonId ?: return false
        val accountable = maker != reviewer &&
            review.proposedBy != review.decidedBy &&
            review.action.signers.none { it.toString() in setOf(reviewer, maker) }
        return accountable &&
            review.state == ProposalState.EXECUTED &&
            approvedAt >= review.proposedAt &&
            approvedAt < checkNotNull(review.expiresAt) &&
            at >= approvedAt &&
            at < current.validUntil &&
            review.action.sameAs(current)
    }

    override fun toString() = "bank-assignment-decision"

    companion object {
        /** Re-hydrate only the persisted proposal returned by the bank store. */
        fun fromBank(row: Proposal<AssignmentEvidence>): AssignmentDecision = AssignmentDecision(row)

        fun propose(id: UUID, snapshot: AssignmentEvidence, staff: StaffIdentity, at: Instant): AssignmentDecision {
            val officer = staff.verifiedPerson()
            require(id != UUID(0, 0) && at < snapshot.validUntil)
            require(officer.person !in snapshot.signers.map(UUID::toString))
            val duration = minOf(Duration.between(at, snapshot.validUntil), Duration.ofDays(1))
            return AssignmentDecision(Proposal.propose(id.toString(), snapshot, officer, at, duration))
        }
    }
}

internal fun StaffIdentity.verifiedPerson(): StaffIdentity {
    require(strongAuth && account.isNotBlank() && account == account.trim())
    require(!account.startsWith("service-account-", ignoreCase = true) && account.none(Char::isISOControl))
    val id = UUID.fromString(requireNotNull(person))
    require(id != UUID(0, 0) && personId == id.toString())
    return this
}
