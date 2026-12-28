// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.model

import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.ProposalState
import java.time.Instant

enum class DebtorLimitDecision { APPROVE, REJECT }
enum class DebtorLimitReviewStatus { PENDING, APPROVED, REJECTED, EXPIRED }

data class DebtorLimitChange(val target: DebtorLimit, val baseline: DebtorLimit?)

data class DebtorLimitReview(val proposal: Proposal<DebtorLimitChange>, val status: DebtorLimitReviewStatus) {
    val id get() = proposal.id
    val debtorIco get() = proposal.action.target.debtorIco
    val proposedLimit get() = proposal.action.target.creditLimit
    val baselineLimit get() = proposal.action.baseline?.creditLimit
    val baselineVersion get() = proposal.action.baseline?.version ?: 0L
    val proposedBy get() = proposal.proposedBy
    val proposedAt get() = proposal.proposedAt
    val expiresAt get() = requireNotNull(proposal.expiresAt)
    val decidedBy get() = proposal.decidedBy
    val decidedAt get() = proposal.decidedAt
    val reason get() = proposal.decisionReason

    fun at(now: Instant): DebtorLimitReview =
        if (proposal.isExpired(now)) copy(status = DebtorLimitReviewStatus.EXPIRED) else this

    companion object {
        fun from(proposal: Proposal<DebtorLimitChange>): DebtorLimitReview {
            val status = when (proposal.state) {
                ProposalState.PROPOSED -> DebtorLimitReviewStatus.PENDING
                ProposalState.EXECUTED -> DebtorLimitReviewStatus.APPROVED
                ProposalState.REJECTED -> DebtorLimitReviewStatus.REJECTED
                else -> error("Uncommitted debtor limit decision")
            }
            return DebtorLimitReview(proposal, status)
        }
    }
}
