// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.application

import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitChange
import com.openbank.factoring.domain.model.DebtorLimitDecision
import com.openbank.factoring.domain.model.DebtorLimitReview
import com.openbank.factoring.domain.model.FactoringEvent
import com.openbank.factoring.domain.model.Money
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.MakerCheckerViolation
import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.StaffIdentity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.transaction.Transactional
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit

private const val MAX_ACTOR_LENGTH = 128
private const val MAX_REASON_LENGTH = 500
private const val MAX_KEY_LENGTH = 256
private const val MAX_PENDING = 100
private const val REVIEW = "DEBTOR_LIMIT_REVIEW"
private val REVIEW_TTL = Duration.ofDays(1)

@ApplicationScoped
class DebtorLimitReviewService @Inject constructor(private val store: FactoringStore, private val clock: Clock) {
    @Transactional
    fun propose(ico: String, limit: Money, key: String, identity: StaffIdentity): DebtorLimitReview {
        validateKey(key)
        val target = DebtorLimit(ico, limit)
        val fingerprint = hash("PROPOSE_LIMIT", ico, limit, actorHash(identity))
        return store.command(key, fingerprint, REVIEW, ::get) {
            val baseline = store.lockDebtorLimit(ico)
            val proposal = Proposal.propose(
                Ids.newId().toString(),
                DebtorLimitChange(target, baseline),
                identity,
                now(),
                REVIEW_TTL,
            )
            val review = DebtorLimitReview.from(proposal)
            store.saveLimitReview(review)
            record(review, "DEBTOR_LIMIT_PROPOSED", identity.account)
            review.id to review
        }
    }

    @Transactional
    fun decide(
        id: String,
        decision: DebtorLimitDecision,
        reason: String,
        key: String,
        identity: StaffIdentity,
    ): DebtorLimitReview {
        validateKey(key)
        require(reason.isNotBlank() && reason.length <= MAX_REASON_LENGTH && reason.none(Char::isISOControl)) {
            "Decision reason must contain 1 to 500 printable characters"
        }
        require(identity.strongAuth) { "Checker must authenticate with a second factor" }
        val fingerprint = hash("DECIDE_LIMIT", id, decision, reason, actorHash(identity))
        return store.command(key, fingerprint, REVIEW, ::get) {
            val review = store.lockLimitReview(id) ?: throw FactoringNotFoundException("Debtor limit review not found")
            val result = resolve(review, decision, reason, identity)
            store.saveLimitReview(result)
            record(result, "DEBTOR_LIMIT_${result.status}", identity.account)
            id to result
        }
    }

    @Transactional
    fun get(id: String): DebtorLimitReview =
        store.limitReview(id)?.at(now()) ?: throw FactoringNotFoundException("Debtor limit review not found")

    @Transactional
    fun pending(): List<DebtorLimitReview> = store.pendingLimitReviews(now(), MAX_PENDING)

    private fun resolve(
        review: DebtorLimitReview,
        decision: DebtorLimitDecision,
        reason: String,
        identity: StaffIdentity,
    ): DebtorLimitReview {
        // Wait for any concurrent funding before reading both the current version and the decision time.
        val current = store.lockDebtorLimit(review.debtorIco)
        val at = now()
        val resolved = try {
            when (decision) {
                DebtorLimitDecision.REJECT -> review.proposal.rejectBy(identity, at, reason)
                DebtorLimitDecision.APPROVE -> review.proposal.approveBy(identity, at, reason).markExecuted(at)
            }
        } catch (e: MakerCheckerViolation) {
            throw FactoringConflictException("Decision requires an open proposal and an independent MFA checker", e)
        }
        if (decision == DebtorLimitDecision.APPROVE) checkCapacity(review, current)
        return DebtorLimitReview.from(resolved)
    }

    private fun checkCapacity(review: DebtorLimitReview, current: DebtorLimit?) {
        if (current != review.proposal.action.baseline) {
            throw FactoringConflictException("Debtor limit changed after proposal")
        }
        val used = exposure(store.activeOfDebtor(review.debtorIco))
        if (review.proposedLimit < used) throw FactoringConflictException("Proposed limit is below current exposure")
    }

    private fun record(review: DebtorLimitReview, type: String, actor: String) {
        val details = "review=${review.id},baselineVersion=${review.baselineVersion},limit=${review.proposedLimit}"
        store.appendEvent(FactoringEvent(Ids.newId().toString(), review.debtorIco, type, actor, details, now()))
    }

    private fun validateKey(key: String) {
        require(key.isNotBlank() && key.length <= MAX_KEY_LENGTH && key.none(Char::isISOControl)) {
            "Idempotency key must contain 1 to 256 printable characters"
        }
    }

    private fun actorHash(identity: StaffIdentity): String {
        val person = requireNotNull(identity.person) { "A staff person is required" }
        require(identity.account.isNotBlank() && identity.account == identity.account.trim()) {
            "Staff account required"
        }
        require(identity.account.length <= MAX_ACTOR_LENGTH && person.length <= MAX_ACTOR_LENGTH) {
            "Staff identifier is too long"
        }
        require(identity.account.none(Char::isISOControl) && person.none(Char::isISOControl)) {
            "Invalid staff identifier"
        }
        return hash(identity.account, person)
    }

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MICROS)
}
