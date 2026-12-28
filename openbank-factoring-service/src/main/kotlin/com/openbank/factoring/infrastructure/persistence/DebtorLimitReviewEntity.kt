// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitChange
import com.openbank.factoring.domain.model.DebtorLimitReview
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus
import com.openbank.factoring.domain.model.Money
import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.ProposalState
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Instant

@Entity
@Table(name = "factoring_debtor_limit_reviews")
class DebtorLimitReviewEntity(
    @Id var id: String = "",
    @Column(name = "debtor_ico", nullable = false) var debtorIco: String = "",
    @Column(name = "proposed_limit", nullable = false) var proposedLimit: BigDecimal = BigDecimal.ZERO,
    @Column(name = "baseline_limit") var baselineLimit: BigDecimal? = null,
    @Column(name = "baseline_version", nullable = false) var baselineVersion: Long = 0,
    @Column(name = "proposed_by", nullable = false) var proposedBy: String = "",
    @Column(name = "proposer_person_id", nullable = false) var proposerPersonId: String = "",
    @Column(name = "proposed_at", nullable = false) var proposedAt: Instant = Instant.now(),
    @Column(name = "expires_at", nullable = false) var expiresAt: Instant = Instant.now(),
    @Column(nullable = false) var status: String = "",
    @Column(name = "decided_by") var decidedBy: String? = null,
    @Column(name = "decider_person_id") var deciderPersonId: String? = null,
    @Column(name = "decided_at") var decidedAt: Instant? = null,
    @Column var reason: String? = null,
)

internal fun DebtorLimitReviewEntity.toReview(): DebtorLimitReview {
    val target = DebtorLimit(debtorIco, Money.czk(proposedLimit.toPlainString()))
    val baseline = baselineLimit?.let { DebtorLimit(debtorIco, Money.czk(it.toPlainString()), baselineVersion) }
    val state = when (DebtorLimitReviewStatus.valueOf(status)) {
        DebtorLimitReviewStatus.PENDING -> ProposalState.PROPOSED
        DebtorLimitReviewStatus.APPROVED -> ProposalState.EXECUTED
        DebtorLimitReviewStatus.REJECTED -> ProposalState.REJECTED
        DebtorLimitReviewStatus.EXPIRED -> error("Expiry is derived from the proposal deadline")
    }
    return DebtorLimitReview.from(
        Proposal(
            id = id,
            action = DebtorLimitChange(target, baseline),
            proposedBy = proposedBy,
            proposerPersonId = proposerPersonId,
            proposedAt = proposedAt,
            expiresAt = expiresAt,
            state = state,
            decidedBy = decidedBy,
            decidedByPersonId = deciderPersonId,
            decisionReason = reason,
            decidedAt = decidedAt,
            executedAt = decidedAt.takeIf { state == ProposalState.EXECUTED },
        ),
    )
}

internal fun DebtorLimitReview.toEntity() = DebtorLimitReviewEntity(
    id = id,
    debtorIco = debtorIco,
    proposedLimit = proposedLimit.amount,
    baselineLimit = baselineLimit?.amount,
    baselineVersion = baselineVersion,
    proposedBy = proposedBy,
    proposerPersonId = requireNotNull(proposal.proposerPersonId),
    proposedAt = proposedAt,
    expiresAt = expiresAt,
    status = status.name,
    decidedBy = decidedBy,
    deciderPersonId = proposal.decidedByPersonId,
    decidedAt = decidedAt,
    reason = reason,
)
