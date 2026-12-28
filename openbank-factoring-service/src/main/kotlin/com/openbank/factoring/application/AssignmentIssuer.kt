// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.domain.model.AssignmentCase
import com.openbank.factoring.domain.model.AssignmentDecision
import com.openbank.factoring.domain.model.AssignmentEvidence
import com.openbank.factoring.domain.model.AssignmentVote
import com.openbank.factoring.domain.model.verifiedPerson
import com.openbank.libs.governance.StaffIdentity
import java.time.Clock
import java.util.UUID

/** Resolve the existing, bank-retained contract by reference; request DTOs cannot define a roster or a facility. */
internal fun interface LiveAssignmentCase {
    suspend fun current(ceremony: UUID): AssignmentEvidence?
}

/** Independent KYB read from Delegation. Representation alone never creates a product right. */
internal fun interface AssignmentRepresentation {
    suspend fun confirm(scope: AssignmentEvidence): Boolean
}

/** Persist the immutable review and audit event atomically. Refuse superseded versions and duplicate ceremonies. */
internal interface AssignmentRegister {
    fun pending(id: UUID): AssignmentDecision?
    fun executed(ceremony: UUID): AssignmentDecision?
    fun insertIfCurrent(draft: AssignmentDecision): Boolean
    fun finishOnce(prior: AssignmentDecision, result: AssignmentDecision): Boolean
}

internal enum class BankAssignmentAction { PROPOSE, DECIDE }

/** Bound to staff authentication and a distinct action decision, never to a company or client token. */
internal fun interface AssignmentDeskPolicy {
    fun permits(staff: StaffIdentity, action: BankAssignmentAction, ceremony: UUID): Boolean
}

/** Internal product decision service. Protected staff actions supply identities, not request-body fields. */
internal class AssignmentIssuer(
    private val source: LiveAssignmentCase,
    private val representation: AssignmentRepresentation,
    private val register: AssignmentRegister,
    private val clock: Clock,
    private val policy: AssignmentDeskPolicy,
) {
    suspend fun propose(id: UUID, ceremony: UUID, maker: StaffIdentity): AssignmentDecision {
        maker.verifiedPerson()
        require(policy.permits(maker, BankAssignmentAction.PROPOSE, ceremony))
        val snapshot = requireNotNull(verified(ceremony))
        require(policy.permits(maker, BankAssignmentAction.PROPOSE, ceremony))
        val decision = AssignmentDecision.propose(id, snapshot, maker, clock.instant())
        check(register.insertIfCurrent(decision)) { "Decision already retained or subject changed" }
        return decision
    }

    suspend fun decide(id: UUID, vote: AssignmentVote, checker: StaffIdentity): AssignmentDecision {
        checker.verifiedPerson()
        val pending = checkNotNull(register.pending(id))
        require(policy.permits(checker, BankAssignmentAction.DECIDE, pending.review.action.scope.ceremony))
        check(pending.review.id == id.toString() && pending.review.isOpen(clock.instant()))
        val evidence = if (vote == AssignmentVote.ACCEPT) verified(pending.review.action.scope.ceremony) else null
        require(policy.permits(checker, BankAssignmentAction.DECIDE, pending.review.action.scope.ceremony))
        val resolution = pending.decide(vote, checker, clock.instant(), evidence)
        check(register.finishOnce(pending, resolution)) { "Assignment review changed" }
        return resolution
    }

    /** Recheck this bank decision before the device challenge and before acting on its result. */
    suspend fun retainedFor(wanted: AssignmentCase): AssignmentDecision? {
        val retained = register.executed(wanted.ceremony) ?: return null
        if (retained.review.action.scope != wanted) return null
        val fresh = verified(wanted.ceremony) ?: return null
        val checked = register.executed(wanted.ceremony) ?: return null
        val now = clock.instant()
        return retained.takeIf {
            it.review.id == checked.review.id &&
                it.review.executedAt == checked.review.executedAt &&
                it.review.decidedByPersonId == checked.review.decidedByPersonId &&
                it.retained(now, fresh) &&
                checked.retained(now, fresh)
        }
    }

    /**
     * A positive decision identifies one bank case only. Delegation still owns the signer
     * order, challenge reservation, directory decision and live statutory representation.
     */
    suspend fun forDelegation(wanted: AssignmentCase): IssuedAssignment? {
        val retained = retainedFor(wanted) ?: return null
        return IssuedAssignment(UUID.fromString(retained.review.id), retained.review.action)
    }

    private suspend fun verified(id: UUID): AssignmentEvidence? {
        val before = source.current(id) ?: return null
        if (before.scope.ceremony != id || clock.instant() >= before.validUntil) return null
        if (!representation.confirm(before)) return null
        val after = source.current(id) ?: return null
        return after.takeIf { before.sameAs(it) && clock.instant() < it.validUntil }
    }
}

/** Internal bank result. Carries neither staff identity nor an approval for funding or review. */
internal class IssuedAssignment(val decisionId: UUID, val evidence: AssignmentEvidence) {
    override fun toString() = "bank-approved-assignment"
}
