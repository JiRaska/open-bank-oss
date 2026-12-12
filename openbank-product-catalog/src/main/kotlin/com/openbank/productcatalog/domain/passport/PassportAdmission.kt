// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.market.PassportMode
import java.time.Instant
import java.util.UUID

/**
 * Read-side model of an ADR-0380 passport grant and a framework-free dry run of admission.
 *
 * The authoritative admission lives in plpgsql (`admit_passport_account`,
 * `admit_passport_commitment`, `issue_passport_account_permit`, V17-V22) because it must hold the
 * grant row lock that revocation also takes. This file restates the same predicates over a snapshot
 * so an operator can ask "would this be admitted?" without issuing or consuming a permit. Every
 * predicate below names the SQL condition it mirrors; `PassportAdmissionSimulationParityTest` runs
 * both over the same fixtures and fails if they ever disagree.
 */
enum class PassportGrantState { PROPOSED, APPROVED, REVOKED, EXPIRED }

data class PassportGrantView(
    val id: UUID,
    val bankId: UUID,
    val establishmentId: UUID,
    val hostCountry: String,
    val mode: PassportMode,
    val offeringId: UUID,
    val channel: String,
    val customerSegment: String,
    val packSetDigest: String,
    val evidenceRef: String,
    val proposedBy: UUID,
    val approvedBy: UUID?,
    val approvedAt: Instant?,
    val approvalReason: String?,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant,
    val revokedAt: Instant?,
    val revokedBy: UUID?,
    val revokeReason: String?,
) {
    /** Revocation wins over expiry, expiry over approval. The clock is always explicit. */
    fun stateAt(at: Instant): PassportGrantState = when {
        revokedAt != null && !revokedAt.isAfter(at) -> PassportGrantState.REVOKED
        !at.isBefore(effectiveUntil) -> PassportGrantState.EXPIRED
        approvedAt != null && !approvedAt.isAfter(at) -> PassportGrantState.APPROVED
        else -> PassportGrantState.PROPOSED
    }
}

/** The catalogue revision a simulated operation pins, as admission reads it. */
data class RevisionSnapshot(
    val id: UUID,
    val offeringId: UUID,
    val state: String,
    val effectiveFrom: Instant,
    val effectiveTo: Instant?,
)

data class PassportAdmissionQuery(
    val bankId: UUID,
    val establishmentId: UUID,
    val hostCountry: String,
    val mode: PassportMode,
    val revisionId: UUID,
    val offeringId: UUID?,
    val channel: String,
    val customerSegment: String,
    val packSetDigest: String?,
    val operation: PassportOperation,
    val evaluationTime: Instant,
)

/**
 * The operation a dry run asks about. The two wire vocabularies stay separate, exactly as the
 * admission endpoints publish them: account admission takes OPEN/ACTIVATE, commitment admission
 * SIGN/DISBURSE.
 */
sealed interface PassportOperation {
    val account: Boolean
}

enum class PassportAccountOperation : PassportOperation {
    OPEN,
    ACTIVATE,
    ;

    override val account: Boolean get() = true
}

enum class PassportCommitmentOperation : PassportOperation {
    SIGN,
    DISBURSE,
    ;

    override val account: Boolean get() = false
}

enum class PassportRefusalReason(val message: String) {
    REVISION_NOT_FOUND("The product revision does not exist."),
    REVISION_NOT_IN_OFFERING("The product revision belongs to a different offering."),
    NO_MATCHING_GRANT("No grant matches this bank, establishment, host country, mode, offering, channel and segment."),
    GRANT_NOT_APPROVED("The matching grant has not been approved by a second person."),
    COUNTRY_PACK_NOT_APPROVED("The matching grant has no approved country-pack snapshot for its exact scope."),
    GRANT_REVOKED("The matching grant has been revoked."),
    GRANT_NOT_YET_EFFECTIVE("The matching grant is not yet effective at the evaluation time."),
    GRANT_EXPIRED("The matching grant's effective window has ended."),
    HOST_COUNTRY_NOT_IN_OFFERING_MARKET("The offering's market does not list the grant's host country."),
    REVISION_NOT_PUBLISHED("The product revision is not published."),
    REVISION_NOT_EFFECTIVE("The product revision is not effective at the evaluation time."),
    BRANCH_ACCOUNT_NOT_LAUNCHED("Branch account operations are not enabled in this runtime."),
}

enum class PassportCheck(val refusal: PassportRefusalReason?) {
    GRANT_APPROVED(PassportRefusalReason.GRANT_NOT_APPROVED),
    COUNTRY_PACK_APPROVED(PassportRefusalReason.COUNTRY_PACK_NOT_APPROVED),
    GRANT_NOT_REVOKED(PassportRefusalReason.GRANT_REVOKED),
    GRANT_EFFECTIVE_FROM(PassportRefusalReason.GRANT_NOT_YET_EFFECTIVE),
    GRANT_NOT_EXPIRED(PassportRefusalReason.GRANT_EXPIRED),
    HOST_COUNTRY_IN_OFFERING_MARKET(PassportRefusalReason.HOST_COUNTRY_NOT_IN_OFFERING_MARKET),
    REVISION_PUBLISHED(PassportRefusalReason.REVISION_NOT_PUBLISHED),
    REVISION_EFFECTIVE(PassportRefusalReason.REVISION_NOT_EFFECTIVE),

    /**
     * Never evaluated by the dry run. Per-party subject evidence is KYC data; answering it per party
     * would let any catalogue reader probe whether a person has verified evidence, and until when.
     * Real admission still checks it under the grant lock.
     */
    SUBJECT_EVIDENCE_VALID(null),
    BRANCH_ACCOUNT_ROUTE_ENABLED(PassportRefusalReason.BRANCH_ACCOUNT_NOT_LAUNCHED),
}

enum class CheckOutcome { PASSED, FAILED, NOT_EVALUATED }

data class CheckResult(val check: PassportCheck, val outcome: CheckOutcome)

data class CandidateEvaluation(val grantId: UUID, val checks: List<CheckResult>) {
    val admits: Boolean get() = checks.none { it.outcome == CheckOutcome.FAILED }
    val firstFailure: PassportCheck? get() = checks.firstOrNull { it.outcome == CheckOutcome.FAILED }?.check
    private val passed: Int get() = checks.count { it.outcome == CheckOutcome.PASSED }
    internal val rank: Int get() = passed
}

enum class PassportAdmissionDecision {
    /**
     * Every check the catalogue can answer without per-party data passed. Real admission additionally
     * requires live verified subject evidence for the party, which the dry run never reads.
     */
    ADMIT_IF_SUBJECT_EVIDENCE,
    REFUSE,
}

data class PassportAdmissionSimulation(
    val decision: PassportAdmissionDecision,
    val matchingGrantIds: List<UUID>,
    val reason: PassportRefusalReason?,
    val candidates: List<CandidateEvaluation>,
) {
    /** True exactly when real admission would admit a party holding live subject evidence. */
    val wouldAdmit: Boolean get() = decision == PassportAdmissionDecision.ADMIT_IF_SUBJECT_EVIDENCE
}

/** Everything admission reads for one candidate grant, captured once. */
data class CandidateFacts(
    val grant: PassportGrantView,
    val offeringMarketCountries: Set<String>,
    val countryPackApproved: Boolean,
)

object PassportAdmissionSimulator {
    /**
     * @param branchAccountsEnabled mirrors `PassportAccountAdmissionResource`'s launch gate: outside the
     *   isolated integration runtime a BRANCH grant cannot admit OPEN/ACTIVATE.
     */
    fun simulate(
        query: PassportAdmissionQuery,
        revision: RevisionSnapshot?,
        candidates: List<CandidateFacts>,
        branchAccountsEnabled: Boolean,
    ): PassportAdmissionSimulation {
        if (revision == null) return refuse(PassportRefusalReason.REVISION_NOT_FOUND)
        if (query.offeringId != null && query.offeringId != revision.offeringId) {
            return refuse(PassportRefusalReason.REVISION_NOT_IN_OFFERING)
        }
        val scoped = candidates.filter { matchesScope(it.grant, query, revision) }.sortedBy { it.grant.id }
        if (scoped.isEmpty()) return refuse(PassportRefusalReason.NO_MATCHING_GRANT)
        val evaluations = scoped.map { evaluate(it, query, revision, branchAccountsEnabled) }
        val admitting = evaluations.filter { it.admits }
        if (admitting.isNotEmpty()) {
            return PassportAdmissionSimulation(
                decision = PassportAdmissionDecision.ADMIT_IF_SUBJECT_EVIDENCE,
                matchingGrantIds = admitting.map { it.grantId },
                reason = null,
                candidates = evaluations,
            )
        }
        // Report the candidate that got furthest; ties break on grant id, so the reason is stable.
        val closest = evaluations.maxWith(compareBy<CandidateEvaluation> { it.rank }.thenByDescending { it.grantId })
        return PassportAdmissionSimulation(
            decision = PassportAdmissionDecision.REFUSE,
            matchingGrantIds = emptyList(),
            reason = requireNotNull(closest.firstFailure?.refusal),
            candidates = evaluations,
        )
    }

    /**
     * Scope equality: the commitment path's `g.host_country = p_country AND g.bank_id = p_bank ...`
     * and the permit's `IS DISTINCT FROM` tuple. The account path takes a grant id and so carries the
     * grant's own scope, which is the same equality from the other side.
     */
    private fun matchesScope(grant: PassportGrantView, query: PassportAdmissionQuery, revision: RevisionSnapshot) =
        grant.bankId == query.bankId &&
            grant.establishmentId == query.establishmentId &&
            grant.hostCountry == query.hostCountry &&
            grant.mode == query.mode &&
            grant.offeringId == revision.offeringId &&
            grant.channel == query.channel &&
            grant.customerSegment == query.customerSegment &&
            (query.packSetDigest == null || grant.packSetDigest == query.packSetDigest)

    private fun evaluate(
        facts: CandidateFacts,
        query: PassportAdmissionQuery,
        revision: RevisionSnapshot,
        branchAccountsEnabled: Boolean,
    ): CandidateEvaluation {
        val grant = facts.grant
        val at = query.evaluationTime
        fun result(check: PassportCheck, passed: Boolean?) = CheckResult(
            check,
            when (passed) {
                null -> CheckOutcome.NOT_EVALUATED
                true -> CheckOutcome.PASSED
                false -> CheckOutcome.FAILED
            },
        )
        val checks = listOf(
            // issue_passport_account_permit: grant_row.approved_by IS NULL
            result(PassportCheck.GRANT_APPROVED, grant.approvedAt != null && !grant.approvedAt.isAfter(at)),
            // consume_passport_account_permit: approved pack in the exact grant scope before first UPDATE
            result(PassportCheck.COUNTRY_PACK_APPROVED, facts.countryPackApproved),
            // ... OR grant_row.revoked_at IS NOT NULL
            result(PassportCheck.GRANT_NOT_REVOKED, grant.revokedAt == null || grant.revokedAt.isAfter(at)),
            // ... OR at_time < grant_row.effective_from
            result(PassportCheck.GRANT_EFFECTIVE_FROM, !at.isBefore(grant.effectiveFrom)),
            // ... OR at_time >= grant_row.effective_until
            result(PassportCheck.GRANT_NOT_EXPIRED, at.isBefore(grant.effectiveUntil)),
            // market -> 'countries' ? grant_row.host_country
            result(PassportCheck.HOST_COUNTRY_IN_OFFERING_MARKET, grant.hostCountry in facts.offeringMarketCountries),
            // catalog_revisions: state = 'PUBLISHED'
            result(PassportCheck.REVISION_PUBLISHED, revision.state == "PUBLISHED"),
            // effective_from <= at_time AND (effective_to IS NULL OR effective_to > at_time)
            result(
                PassportCheck.REVISION_EFFECTIVE,
                !revision.effectiveFrom.isAfter(at) &&
                    (revision.effectiveTo == null || revision.effectiveTo.isAfter(at)),
            ),
            // passport_grant_subject_evidence: deliberately never read here (KYC data, see the check's KDoc)
            result(PassportCheck.SUBJECT_EVIDENCE_VALID, null),
            // PassportAccountAdmissionResource: BRANCH account operations outside the TEST launch mode
            result(
                PassportCheck.BRANCH_ACCOUNT_ROUTE_ENABLED,
                !(query.operation.account && grant.mode == PassportMode.BRANCH && !branchAccountsEnabled),
            ),
        )
        return CandidateEvaluation(grant.id, checks)
    }

    private fun refuse(reason: PassportRefusalReason) =
        PassportAdmissionSimulation(PassportAdmissionDecision.REFUSE, emptyList(), reason, emptyList())
}
