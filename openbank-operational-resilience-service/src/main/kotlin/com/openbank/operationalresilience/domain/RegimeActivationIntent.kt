// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.governance.MakerCheckerViolation
import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.StaffIdentity
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Exact signed artifact, scope, revision and activation interval that the maker/checker approve. */
data class RegimeActivationIntent(
    val scope: EvaluationScope,
    val regimeId: String,
    val version: Int,
    val envelopeHash: String,
    val expectedScopeRevision: Long,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val reason: String,
    val rollbackOf: UUID? = null,
) {
    init {
        require(regimeId.isNotBlank() && version > 0)
        require(Regex("^[0-9a-f]{64}$").matches(envelopeHash))
        require(expectedScopeRevision >= 0)
        require(effectiveUntil == null || effectiveUntil > effectiveFrom)
        require(reason.isNotBlank() && reason.length <= MAX_REASON_LENGTH)
    }
}

data class ActivationProposalRecord(val revision: Int, val proposal: Proposal<RegimeActivationIntent>) {
    companion object {
        fun propose(
            id: UUID,
            intent: RegimeActivationIntent,
            staff: StaffIdentity,
            at: Instant,
        ): ActivationProposalRecord = ActivationProposalRecord(
            1,
            makerChecker {
                Proposal.propose(id.toString(), intent, staff, at, Duration.ofDays(1))
            },
        )
    }

    fun approve(expectedRevision: Int, staff: StaffIdentity, at: Instant): ActivationProposalRecord {
        requireRevision(expectedRevision)
        return copy(revision = revision + 1, proposal = makerChecker { proposal.approveBy(staff, at) })
    }

    fun execute(expectedRevision: Int, staff: StaffIdentity, at: Instant): ActivationProposalRecord {
        requireRevision(expectedRevision)
        if (staff.person == null || !staff.strongAuth) throw AccessDenied()
        if (!at.isBefore(requireNotNull(proposal.expiresAt))) throw Conflict("Activation approval expired")
        return copy(revision = revision + 1, proposal = makerChecker { proposal.markExecuted(at) })
    }

    private fun requireRevision(expectedRevision: Int) {
        if (revision != expectedRevision) throw Conflict("Stale activation proposal revision")
    }
}

private inline fun <T> makerChecker(action: () -> T): T = try {
    action()
} catch (error: MakerCheckerViolation) {
    throw Conflict("Activation proposal transition refused", internalDetail = error.message, cause = error)
}

private const val MAX_REASON_LENGTH = 2048
