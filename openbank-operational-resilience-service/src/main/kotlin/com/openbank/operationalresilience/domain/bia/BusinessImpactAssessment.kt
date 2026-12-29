// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain.bia

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.StaffIdentity
import java.time.Duration
import java.time.Instant

/** An impact described by the business owner at a particular duration of disruption. */
data class ImpactAtDuration(
    val after: Duration,
    val financial: String,
    val customer: String,
    val regulatory: String,
    val operational: String,
    val reputational: String,
) {
    init {
        require(!after.isNegative && !after.isZero) { "Impact duration must be positive" }
        require(listOf(financial, customer, regulatory, operational, reputational).all { it.isNotBlank() }) {
            "Each impact dimension must be described or explicitly marked unknown"
        }
    }
}

/** Business targets. Measurements from an exercise are recorded separately. */
data class RecoveryTargets(
    val maximumTolerableDisruption: Duration,
    val recoveryTimeObjective: Duration,
    val recoveryPointObjective: Duration?,
    val minimumService: String,
) {
    init {
        require(!maximumTolerableDisruption.isNegative && !maximumTolerableDisruption.isZero)
        require(!recoveryTimeObjective.isNegative && !recoveryTimeObjective.isZero)
        require(recoveryTimeObjective <= maximumTolerableDisruption) { "RTO exceeds tolerable disruption" }
        require(recoveryPointObjective == null || !recoveryPointObjective.isNegative)
        require(minimumService.isNotBlank())
    }
}

enum class AssessmentState { DRAFT, SUBMITTED, APPROVED, SUPERSEDED }

/** A revision and its approval evidence. Persistence enforces revision immutability and authorization. */
data class BusinessImpactAssessment(
    val id: String,
    val functionId: String,
    val entityId: String,
    val establishmentId: String,
    val revision: Long,
    val ownerId: String,
    val state: AssessmentState,
    val impactCurve: List<ImpactAtDuration>,
    val targets: RecoveryTargets?,
    val assumptions: String,
    val sourceGraphVersion: String?,
    val submittedBy: String? = null,
    val submittedAccount: String? = null,
    val approvedBy: String? = null,
    val approvedAccount: String? = null,
    val approvedAt: Instant? = null,
) {
    init {
        require(id.isNotBlank() && functionId.isNotBlank() && ownerId.isNotBlank())
        require(entityId.isNotBlank() && establishmentId.isNotBlank())
        require(revision > 0)
        require(impactCurve.map { it.after }.distinct().size == impactCurve.size) { "Duplicate impact duration" }
        require((submittedBy == null) == (submittedAccount == null))
        require(state != AssessmentState.DRAFT || submittedBy == null)
        require(state == AssessmentState.DRAFT || (!submittedBy.isNullOrBlank() && !submittedAccount.isNullOrBlank()))
        if (state == AssessmentState.SUBMITTED) requireReady()
        require((approvedBy == null) == (approvedAt == null))
        require((approvedBy == null) == (approvedAccount == null))
        if (state == AssessmentState.APPROVED || state == AssessmentState.SUPERSEDED) {
            require(!approvedBy.isNullOrBlank() && !approvedAccount.isNullOrBlank() && approvedAt != null)
            require(approvedBy != submittedBy) { "Maker and checker must differ" }
            requireReady()
        } else {
            require(approvedBy == null && approvedAt == null)
        }
    }

    fun submit(actor: StaffIdentity): BusinessImpactAssessment {
        requireState(AssessmentState.DRAFT, "Only a draft can be submitted")
        val person = actor.person ?: throw AccessDenied()
        require(actor.account.isNotBlank())
        requireReady()
        return copy(state = AssessmentState.SUBMITTED, submittedBy = person, submittedAccount = actor.account)
    }

    fun approve(actor: StaffIdentity, at: Instant): BusinessImpactAssessment {
        requireState(AssessmentState.SUBMITTED, "Only a submitted assessment can be approved")
        val person = actor.person?.takeIf { actor.strongAuth && actor.account.isNotBlank() } ?: throw AccessDenied()
        if (person == submittedBy) throw Conflict("Maker and checker must differ")
        return copy(
            state = AssessmentState.APPROVED,
            approvedBy = person,
            approvedAccount = actor.account,
            approvedAt = at,
        )
    }

    fun supersede(): BusinessImpactAssessment {
        requireState(AssessmentState.APPROVED, "Only an approved assessment can be superseded")
        return copy(state = AssessmentState.SUPERSEDED)
    }

    private fun requireState(expected: AssessmentState, message: String) {
        if (state != expected) throw Conflict(message)
    }

    private fun requireReady() {
        require(impactCurve.isNotEmpty()) { "An impact curve is required" }
        requireNotNull(targets) { "Recovery targets are required" }
        require(assumptions.isNotBlank()) { "Assumptions are required" }
        require(!sourceGraphVersion.isNullOrBlank()) { "A dependency graph version is required" }
    }
}
