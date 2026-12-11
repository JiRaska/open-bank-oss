// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.fincrime.pack

import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.audit.decision.DecisionClass
import com.openbank.libs.audit.decision.DecisionEngine
import com.openbank.libs.audit.decision.DecisionEngineKind
import com.openbank.libs.audit.decision.DecisionOutcome
import com.openbank.libs.audit.decision.DecisionReason
import com.openbank.libs.audit.decision.DecisionRecord
import com.openbank.libs.audit.decision.DecisionRecord.Companion.toMap
import com.openbank.libs.audit.decision.DecisionRetentionClass
import com.openbank.libs.audit.decision.InputDigest
import com.openbank.libs.audit.decision.SubjectRef
import com.openbank.libs.governance.Proposal
import java.security.AsymmetricKey
import java.security.GeneralSecurityException
import java.security.PublicKey
import java.security.Signature
import java.security.spec.NamedParameterSpec
import java.time.Instant
import java.util.UUID

/** Identifies the exact comparison independently of who approves it or where it is stored. */
data class CountShadowReplayEvidence(
    val baseline: PackRef,
    val candidate: PackRef,
    val digest: String,
    val evaluatedCases: Int,
    val changedCases: Int,
) {
    init {
        packHash(digest)
        require(evaluatedCases in 0..CountPackReplay.MAX_CASES && changedCases in 0..CountPackReplay.MAX_CASES) {
            "shadow evidence counts exceed the bounded corpus"
        }
    }
}

/** Canonical evidence from the same interpreter used for shadow evaluation. */
object CountShadowReplay {
    fun evidence(
        baseline: CompiledCountPack,
        candidate: CompiledCountPack,
        cases: List<CountReplayCase>,
    ): CountShadowReplayEvidence {
        val corpus = cases.take(CountPackReplay.MAX_CASES + 1).map { case ->
            val observations = case.observations.take(CompiledCountPack.MAX_RULES + 1)
            require(observations.size <= CompiledCountPack.MAX_RULES) { "shadow replay case exceeds its input bound" }
            case.copy(observations = observations)
        }.sortedBy { it.id }
        val differences = CountPackReplay.compare(baseline, candidate, corpus)
        val records = corpus.zip(differences).map { (case, difference) ->
            mapOf(
                "case" to case.id,
                "inputs" to CountPackCanonical.inputHash(case.at, case.observations.sortedBy { it.reference.id }),
                "baseline" to difference.baseline.shadowEvidence(),
                "candidate" to difference.candidate.shadowEvidence(),
                "changed" to difference.behaviorChanged,
            )
        }
        val evidence = CanonicalJson.write(
            mapOf(
                "kind" to "openbank.fincrime.count-replay.v1",
                "baseline" to baseline.reference.fields(),
                "candidate" to candidate.reference.fields(),
                "records" to records,
            ),
        )
        return CountShadowReplayEvidence(
            baseline.reference,
            candidate.reference,
            AuditChain.sha256Hex(evidence),
            differences.count { it.baseline is CountEvaluation.Evaluated && it.candidate is CountEvaluation.Evaluated },
            differences.count { it.behaviorChanged },
        )
    }
}

/** Fields the trusted publisher signs after independent review of this exact replay. */
data class CountShadowEpoch(
    val number: Long,
    val effectiveAt: Instant,
    val signerKeyId: String,
    val proposalId: UUID,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val approvedBy: UUID,
    val approvedAt: Instant,
    val replay: CountShadowReplayEvidence,
) {
    init {
        packIdentifier(signerKeyId)
    }

    fun signingInput(): ByteArray = CanonicalJson.write(
        mapOf(
            "kind" to "openbank.fincrime.count-shadow-epoch.v1",
            "epoch" to number.toString(),
            "effectiveAt" to effectiveAt,
            "signerKeyId" to signerKeyId,
            "proposalId" to proposalId,
            "proposedBy" to proposedBy,
            "proposedAt" to proposedAt,
            "approvedBy" to approvedBy,
            "approvedAt" to approvedAt,
            "baseline" to replay.baseline.fields(),
            "candidate" to replay.candidate.fields(),
            "evidence" to replay.digest,
            "evaluatedCases" to replay.evaluatedCases,
            "changedCases" to replay.changedCases,
        ),
    ).toByteArray(Charsets.UTF_8)
}

/** An observation tied to one verified SHADOW epoch, including explicit incomplete evaluations. */
data class CountShadowEvaluation(
    val epoch: Long,
    val pack: PackRef,
    val replayDigest: String,
    val result: CountEvaluation,
)

/** Immutable request pin. No live activation, remote lookup, threshold write or enforcement. */
class PinnedCountShadowEpoch private constructor(
    private val epoch: CountShadowEpoch,
    private val pack: CompiledCountPack,
    /** True when an ML-DSA-87 half was present and verified for this pin (ADR-0403). */
    val mlDsaVerified: Boolean = false,
) {
    fun evaluate(at: Instant, observations: List<CountObservation>): CountShadowEvaluation {
        require(at >= epoch.effectiveAt) { "decision precedes the pinned shadow epoch" }
        return CountShadowEvaluation(
            epoch.number,
            pack.reference,
            epoch.replay.digest,
            pack.evaluate(pack.reference, at, observations),
        )
    }

    /** The existing DecisionRecord wire payload. [atomic] describes the caller's persistence transaction. */
    fun decisionRecord(
        decisionId: UUID,
        pseudonymousSubject: String,
        at: Instant,
        observations: List<CountObservation>,
        atomic: Boolean,
    ): Map<String, Any?> {
        val inputs = observations.take(CompiledCountPack.MAX_RULES + 1)
        require(inputs.size <= CompiledCountPack.MAX_RULES) { "shadow decision record exceeds its input bound" }
        val ordered = inputs.sortedBy { it.reference.id }
        val result = evaluate(at, ordered).result
        val state = when (result) {
            is CountEvaluation.Evaluated -> DecisionOutcome.Shadow.Result.EVALUATED
            is CountEvaluation.Incomplete -> DecisionOutcome.Shadow.Result.INCOMPLETE
        }
        val reasons = when (result) {
            is CountEvaluation.Evaluated -> result.findings.map { DecisionReason(it.reason.value, it.ruleId) }
            is CountEvaluation.Incomplete -> listOf(DecisionReason(result.failure.name))
        }
        return DecisionRecord(
            decisionId = decisionId,
            decisionClass = DecisionClass.SHADOW,
            decidedAt = at,
            inputDigest = InputDigest(CountPackCanonical.inputHash(at, ordered)),
            engine = DecisionEngine(
                DecisionEngineKind.DECISION_TABLE,
                pack.reference.id,
                pack.reference.revision.toString(),
            ),
            outcome = DecisionOutcome.Shadow(
                result = state,
                epoch = epoch.number,
                artifactHash = InputDigest(pack.reference.contentHash),
                approvedEvidenceHash = InputDigest(epoch.replay.digest),
                outputHash = InputDigest(AuditChain.sha256Hex(CanonicalJson.write(result.shadowEvidence()))),
            ),
            reasons = reasons,
            subjectRef = SubjectRef(pseudonymousSubject),
            atomic = atomic,
            retentionClass = DecisionRetentionClass.AUDIT_LOG_5Y,
        ).toMap()
    }

    companion object {
        /**
         * [trustedKeys] and [approvalIsCurrent] come from publisher-independent trust configuration.
         * The approval check compares the proposal, exact replay and current reviewer authority.
         * The caller supplies replay recomputed from the approved corpus. Persistence must compare
         * and set the epoch separately; verification creates only an immutable request pin.
         */
        /** Binary-compatible entry point for callers compiled before ML-DSA verification was added. */
        fun verify(
            epoch: CountShadowEpoch,
            signature: ByteArray,
            pack: CompiledCountPack,
            replay: CountShadowReplayEvidence,
            trustedKeys: Map<String, PublicKey>,
            at: Instant,
            approvalIsCurrent: (CountShadowEpoch, PackDomain) -> Boolean,
        ): PinnedCountShadowEpoch = verify(
            epoch = epoch,
            signature = signature,
            pack = pack,
            replay = replay,
            trustedKeys = trustedKeys,
            at = at,
            mlDsaSignature = null,
            trustedMlDsaKeys = emptyMap(),
            mlDsaRequired = false,
            approvalIsCurrent = approvalIsCurrent,
        )

        fun verify(
            epoch: CountShadowEpoch,
            signature: ByteArray,
            pack: CompiledCountPack,
            replay: CountShadowReplayEvidence,
            trustedKeys: Map<String, PublicKey>,
            at: Instant,
            mlDsaSignature: ByteArray? = null,
            trustedMlDsaKeys: Map<String, PublicKey> = emptyMap(),
            mlDsaRequired: Boolean = false,
            approvalIsCurrent: (CountShadowEpoch, PackDomain) -> Boolean,
        ): PinnedCountShadowEpoch {
            require(epoch.number > 0 && epoch.effectiveAt <= at) { "invalid shadow epoch" }
            require(epoch.replay == replay && replay.candidate == pack.reference && replay.evaluatedCases > 0) {
                "shadow epoch requires the exact nonzero replay evidence for this pack"
            }
            require(epoch.proposedAt <= epoch.approvedAt && epoch.approvedAt <= epoch.effectiveAt) {
                "shadow epoch cannot precede its independent approval"
            }
            val key = requireNotNull(trustedKeys[epoch.signerKeyId]) { "unknown shadow signer key" }
            require(verifySignature(key, epoch.signingInput(), signature)) { "invalid shadow epoch signature" }
            requireMlDsa87Keys(trustedMlDsaKeys)
            require(mlDsaSignature != null || !mlDsaRequired) { "shadow epoch requires its ML-DSA signature" }
            if (mlDsaSignature != null) {
                // ADR-0403 D2/D3 step 1: an ML-DSA half is checked over the SAME canonical bytes whenever
                // present. A present half that cannot be checked (no trusted key) fails closed, not open.
                val pqKey = requireNotNull(trustedMlDsaKeys[epoch.signerKeyId]) { "unknown shadow ML-DSA signer key" }
                require(verifyMlDsa(pqKey, epoch.signingInput(), mlDsaSignature)) {
                    "invalid shadow epoch ML-DSA signature"
                }
            } else if (trustedMlDsaKeys.containsKey(epoch.signerKeyId)) {
                // Detectable stripping: this signer has an ML-DSA key but the envelope carries no half.
                logger.log(
                    System.Logger.Level.WARNING,
                    "shadow epoch {0} from signer {1} has no ML-DSA signature although one is trusted",
                    epoch.number,
                    epoch.signerKeyId,
                )
            }
            Proposal(epoch.proposalId.toString(), epoch.replay, epoch.proposedBy.toString(), epoch.proposedAt)
                .approve(epoch.approvedBy.toString(), epoch.approvedAt)
            require(approvalIsCurrent(epoch, pack.domain)) { "exact shadow approval is unavailable or unauthorized" }
            return PinnedCountShadowEpoch(epoch, pack, mlDsaSignature != null)
        }

        private fun verifySignature(key: PublicKey, input: ByteArray, signature: ByteArray): Boolean {
            if (signature.size != ED25519_SIGNATURE_BYTES) return false
            return try {
                Signature.getInstance("Ed25519").run {
                    initVerify(key)
                    update(input)
                    verify(signature)
                }
            } catch (_: GeneralSecurityException) {
                false
            }
        }

        private fun verifyMlDsa(key: PublicKey, input: ByteArray, signature: ByteArray): Boolean {
            if (signature.size != ML_DSA_87_SIGNATURE_BYTES) return false
            return try {
                Signature.getInstance(ML_DSA_87).run {
                    initVerify(key)
                    update(input)
                    verify(signature)
                }
            } catch (_: GeneralSecurityException) {
                false
            }
        }

        /**
         * Fails a mis-provisioned key map (ML-DSA-44/65, or any other algorithm) with a precise message.
         * Key loaders should call it when the map is built so the mistake surfaces at load, not at first use.
         */
        fun requireMlDsa87Keys(keys: Map<String, PublicKey>): Map<String, PublicKey> {
            for ((id, key) in keys) {
                require(parameterSet(key) == ML_DSA_87) { "shadow ML-DSA key '$id' must be $ML_DSA_87" }
            }
            return keys
        }

        // The JDK reports algorithm "ML-DSA" for every set; the parameter set lives in the key's params.
        private fun parameterSet(key: PublicKey): String? =
            ((key as? AsymmetricKey)?.params as? NamedParameterSpec)?.name

        private val logger = System.getLogger(PinnedCountShadowEpoch::class.java.name)
        private const val ED25519_SIGNATURE_BYTES = 64
        private const val ML_DSA_87 = "ML-DSA-87"
        private const val ML_DSA_87_SIGNATURE_BYTES = 4627
    }
}

private fun PackRef.fields(): Map<String, Any> = mapOf("id" to id, "revision" to revision, "hash" to contentHash)

private fun CountEvaluation.shadowEvidence(): Map<String, Any?> = when (this) {
    is CountEvaluation.Incomplete -> mapOf("failure" to failure.name, "feature" to featureId)
    is CountEvaluation.Evaluated -> mapOf(
        "inputHash" to inputHash,
        "evaluatedRules" to evaluatedRules,
        "findings" to findings.map {
            mapOf(
                "rule" to it.ruleId,
                "reason" to it.reason.value,
                "effect" to CountPackCanonical.effect(it.effect),
                "reasonVocabulary" to CountPackCanonical.vocabulary(it.reasonVocabulary),
                "severityVocabulary" to it.severityVocabulary?.let(CountPackCanonical::vocabulary),
            )
        },
    )
}
