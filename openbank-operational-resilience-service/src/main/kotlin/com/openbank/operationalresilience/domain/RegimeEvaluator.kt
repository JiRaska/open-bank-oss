// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain

import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.GovernedArtifactVerifier
import com.openbank.libs.governed.GovernedVerification
import com.openbank.libs.governed.HashProfileRegistry
import com.openbank.libs.governed.SignatureVerifier
import java.time.Instant

sealed interface ScopeFact {
    data class Verified(val value: String, val evidenceRef: String) : ScopeFact {
        init {
            require(value.isNotBlank() && evidenceRef.isNotBlank())
        }
    }

    data object Unknown : ScopeFact

    data object Conflicting : ScopeFact
}

data class EvaluationScope(val entityId: String, val establishmentId: String, val arrangementId: String) {
    init {
        require(listOf(entityId, establishmentId, arrangementId).none(String::isBlank))
    }
}

data class ScopeSnapshot(
    val id: String,
    val scope: EvaluationScope,
    val asOf: Instant,
    val facts: Map<ScopeDimension, ScopeFact>,
) {
    init {
        require(id.isNotBlank())
    }
}

/** Persisted activation evidence. Authorization and append-only storage belong to the application boundary. */
data class RegimeActivation(
    val scope: EvaluationScope,
    val artifact: GovernedArtifact<RegimePack>,
    val envelopeHash: String,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val approvalRef: String,
) {
    init {
        require(Regex("^[0-9a-f]{64}$").matches(envelopeHash))
        require(effectiveUntil == null || effectiveUntil > effectiveFrom)
        require(approvalRef.isNotBlank())
    }

    fun isEffectiveAt(at: Instant): Boolean = at >= effectiveFrom && (effectiveUntil == null || at < effectiveUntil)
}

enum class Applicability { APPLICABLE, NOT_APPLICABLE, REVIEW_REQUIRED }

enum class ApplicabilityReason {
    MATCHED_SCOPE,
    OUTSIDE_SCOPE,
    UNCERTAIN_FACTS,
    NO_ACTIVATION,
    OVERLAPPING_ACTIVATIONS,
    INVALID_ARTIFACT,
}

data class PackPin(val id: String, val version: Int, val contentHash: String, val envelopeHash: String)

/** A signed requirement declares an incompatibility; both applicable requirements remain visible. */
data class RequirementConflict(
    val requirementId: String,
    val conflictingRequirementId: String,
    val status: Applicability = Applicability.REVIEW_REQUIRED,
) {
    init {
        require(status == Applicability.REVIEW_REQUIRED)
    }
}

data class RegimeOutcome(
    val regimeId: String,
    val snapshotId: String,
    val asOf: Instant,
    val status: Applicability,
    val reason: ApplicabilityReason,
    val pack: PackPin? = null,
    val missingFacts: List<ScopeDimension> = emptyList(),
    val conflictingFacts: List<ScopeDimension> = emptyList(),
    val sourceRevisionIds: List<String> = emptyList(),
    val artifactRefusalCode: String? = null,
    val applicableRequirementIds: List<String> = emptyList(),
    val requirementConflicts: List<RequirementConflict> = emptyList(),
)

/** Pure evaluation against explicit immutable facts, activation records and a deterministic signature verifier. */
class RegimeEvaluator(
    private val verifier: SignatureVerifier,
    private val registry: HashProfileRegistry = HashProfileRegistry.governedDefault(),
) {
    fun evaluate(
        snapshot: ScopeSnapshot,
        candidateRegimes: Set<String>,
        activations: List<RegimeActivation>,
    ): List<RegimeOutcome> {
        val outcomes = candidateRegimes.sorted().map { regime -> evaluateRegime(regime, snapshot, activations) }
        val applicableIds = outcomes.flatMap { it.applicableRequirementIds }.toSet()
        return outcomes.map { outcome ->
            outcome.copy(
                requirementConflicts = outcome.requirementConflicts.filter {
                    it.conflictingRequirementId in
                        applicableIds
                },
            )
        }
    }

    private fun evaluateRegime(
        regime: String,
        snapshot: ScopeSnapshot,
        activations: List<RegimeActivation>,
    ): RegimeOutcome {
        val matching = activations.filter {
            it.scope == snapshot.scope && it.artifact.id == regime && it.isEffectiveAt(snapshot.asOf)
        }
        return when (matching.size) {
            0 -> review(regime, snapshot, ApplicabilityReason.NO_ACTIVATION)
            1 -> evaluateActivation(regime, snapshot, matching.single())
            else -> review(regime, snapshot, ApplicabilityReason.OVERLAPPING_ACTIVATIONS)
        }
    }

    private fun evaluateActivation(
        regime: String,
        snapshot: ScopeSnapshot,
        activation: RegimeActivation,
    ): RegimeOutcome {
        val artifact = activation.artifact
        if (!matchesIdentity(artifact, regime) || artifact.approvalPolicy.isNullOrBlank()) {
            return review(regime, snapshot, ApplicabilityReason.INVALID_ARTIFACT)
        }
        val verification = GovernedArtifactVerifier.verifyNewPublication(
            artifact,
            registry,
            verifier,
            snapshot.asOf,
            activation.envelopeHash,
        )
        if (verification is GovernedVerification.Refused) {
            return review(regime, snapshot, ApplicabilityReason.INVALID_ARTIFACT).copy(
                artifactRefusalCode = verification.reason.code,
            )
        }
        return evaluateFacts(regime, snapshot, activation)
    }

    private fun matchesIdentity(artifact: GovernedArtifact<RegimePack>, regime: String): Boolean =
        artifact.artifactType == RegimePack.ARTIFACT_TYPE &&
            artifact.schemaRef == RegimePack.SCHEMA_REF &&
            artifact.payload.regimeId == regime

    private fun evaluateFacts(regime: String, snapshot: ScopeSnapshot, activation: RegimeActivation): RegimeOutcome {
        val artifact = activation.artifact
        val dimensions = artifact.payload.scope.map { it.dimension }.sortedBy { it.name }
        val missing = dimensions.filter { snapshot.facts[it] == null || snapshot.facts[it] == ScopeFact.Unknown }
        val conflicts = dimensions.filter { snapshot.facts[it] == ScopeFact.Conflicting }
        val outside = artifact.payload.scope.any { predicate ->
            val fact = snapshot.facts[predicate.dimension]
            fact is ScopeFact.Verified && fact.value !in predicate.allowedValues
        }
        val reason = when {
            missing.isNotEmpty() || conflicts.isNotEmpty() -> ApplicabilityReason.UNCERTAIN_FACTS
            outside -> ApplicabilityReason.OUTSIDE_SCOPE
            else -> ApplicabilityReason.MATCHED_SCOPE
        }
        val status = when (reason) {
            ApplicabilityReason.MATCHED_SCOPE -> Applicability.APPLICABLE
            ApplicabilityReason.OUTSIDE_SCOPE -> Applicability.NOT_APPLICABLE
            else -> Applicability.REVIEW_REQUIRED
        }
        val applicableRequirements = artifact.payload.requirements.filter { status == Applicability.APPLICABLE }
        return RegimeOutcome(
            regimeId = regime,
            snapshotId = snapshot.id,
            asOf = snapshot.asOf,
            status = status,
            reason = reason,
            pack = PackPin(artifact.id, artifact.version, artifact.contentHash, activation.envelopeHash),
            missingFacts = missing,
            conflictingFacts = conflicts,
            sourceRevisionIds = artifact.payload.sources.map { it.id }.sorted(),
            applicableRequirementIds = applicableRequirements.map { it.id }.sorted(),
            requirementConflicts = applicableRequirements.sortedBy { it.id }.flatMap { requirement ->
                requirement.conflictsWith.sorted().map { conflict -> RequirementConflict(requirement.id, conflict) }
            },
        )
    }

    private fun review(regime: String, snapshot: ScopeSnapshot, reason: ApplicabilityReason): RegimeOutcome =
        RegimeOutcome(regime, snapshot.id, snapshot.asOf, Applicability.REVIEW_REQUIRED, reason)
}
