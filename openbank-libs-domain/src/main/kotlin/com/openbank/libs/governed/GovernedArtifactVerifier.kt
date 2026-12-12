// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.governed

import java.time.Instant

/** Outcome of a [SignatureVerifier] check. */
enum class SignatureVerdict { VALID, INVALID, UNKNOWN_KEY }

/**
 * PORT for signature verification (publish-path key as in ADR-0352 §4). The adapter (OpenBao transit or a
 * published public key) belongs in openbank-libs-runtime; this module holds no crypto keys.
 * [envelopeHash] is the signing input as lower-case hex; adapters verify over its UTF-8 bytes.
 */
fun interface SignatureVerifier {
    fun verify(envelopeHash: String, signature: ArtifactSignature): SignatureVerdict
}

/** Stable refusal codes; [code] is the wire/audit form and never changes once released. */
enum class GovernedRefusal(val code: String) {
    UNKNOWN_HASH_PROFILE("governed.unknown_hash_profile"),
    PAYLOAD_NOT_CANONICALISABLE("governed.payload_not_canonicalisable"),
    PAYLOAD_LIMIT_EXCEEDED("governed.payload_limit_exceeded"),
    CONTENT_HASH_MISMATCH("governed.content_hash_mismatch"),
    ENVELOPE_HASH_MISMATCH("governed.envelope_hash_mismatch"),
    APPROVAL_MISSING("governed.approval_missing"),
    APPROVAL_POLICY_MISMATCH("governed.approval_policy_mismatch"),
    UNSIGNED("governed.unsigned"),
    UNSUPPORTED_SIGNING_INPUT("governed.unsupported_signing_input"),
    SIGNATURE_KEY_UNKNOWN("governed.signature_key_unknown"),
    SIGNATURE_INVALID("governed.signature_invalid"),
    NOT_YET_EFFECTIVE("governed.not_yet_effective"),
    EXPIRED("governed.expired"),
    PACK_VERSION_OVERLAP("governed.pack_version_overlap"),
    REF_OUTSIDE_PAYLOAD("governed.ref_outside_payload"),
}

sealed interface GovernedVerification {
    data class Verified(val envelopeHash: String) : GovernedVerification

    data class Refused(val reason: GovernedRefusal, val detail: String) : GovernedVerification
}

/**
 * Verifies a [GovernedArtifact] at an explicit instant. Business refusals are RETURNED, never thrown.
 * Order: content hash with the artefact's own named profile (unknown profile = refuse), envelope
 * hash (against [expectedEnvelopeHash] when a pin is supplied), approval against the declared
 * `approvalPolicy`, signature via the port, interval.
 */
object GovernedArtifactVerifier {
    fun verify(
        artifact: GovernedArtifact<*>,
        registry: HashProfileRegistry,
        verifier: SignatureVerifier,
        at: Instant,
        expectedEnvelopeHash: String? = null,
    ): GovernedVerification {
        val profile = registry.find(artifact.hashProfile)
            ?: return refuse(
                GovernedRefusal.UNKNOWN_HASH_PROFILE,
                "hash profile '${artifact.hashProfile}' is not registered",
            )
        checkContent(artifact, profile)?.let { return it }
        val envelopeHash = artifact.envelopeHash()
        if (expectedEnvelopeHash != null && expectedEnvelopeHash != envelopeHash) {
            return refuse(GovernedRefusal.ENVELOPE_HASH_MISMATCH, "envelope hashes to $envelopeHash")
        }
        checkApproval(artifact)?.let { return it }
        val signature = artifact.signature ?: return refuse(GovernedRefusal.UNSIGNED, "artefact carries no signature")
        if (signature.signingInputProfile != ArtifactSignature.SIGNING_INPUT_ENVELOPE_HASH_V1) {
            return refuse(GovernedRefusal.UNSUPPORTED_SIGNING_INPUT, "signing input '${signature.signingInputProfile}'")
        }
        when (verifier.verify(envelopeHash, signature)) {
            SignatureVerdict.VALID -> Unit
            SignatureVerdict.INVALID -> return refuse(GovernedRefusal.SIGNATURE_INVALID, "key '${signature.keyId}'")
            SignatureVerdict.UNKNOWN_KEY -> return refuse(
                GovernedRefusal.SIGNATURE_KEY_UNKNOWN,
                "key '${signature.keyId}'",
            )
        }
        if (at < artifact.effectiveFrom) {
            return refuse(GovernedRefusal.NOT_YET_EFFECTIVE, "effective from ${artifact.effectiveFrom}")
        }
        if (!artifact.isEffectiveAt(at)) {
            return refuse(GovernedRefusal.EXPIRED, "ended at ${artifact.effectiveUntil?.exclusiveEnd()} (exclusive)")
        }
        return GovernedVerification.Verified(envelopeHash)
    }

    /**
     * Verifies a NEW publication (ADR-0394 D7 point 4): every cross-artefact reference lives in `payload`,
     * covered by `contentHash`, so the v1 envelope's metadata `dependencies` must be empty. The envelope
     * schema declares `dependencies` as its only reference-carrying field, which makes the rule decidable.
     * Existing signed v1 artefacts are verified with [verify], which keeps their dependencies and hash.
     */
    fun verifyNewPublication(
        artifact: GovernedArtifact<*>,
        registry: HashProfileRegistry,
        verifier: SignatureVerifier,
        at: Instant,
        expectedEnvelopeHash: String? = null,
    ): GovernedVerification {
        if (artifact.dependencies.isNotEmpty()) {
            return refuse(
                GovernedRefusal.REF_OUTSIDE_PAYLOAD,
                "${artifact.dependencies.size} reference(s) in envelope dependencies; references belong in payload",
            )
        }
        return verify(artifact, registry, verifier, at, expectedEnvelopeHash)
    }

    /**
     * Set-level check (ADR-0394 D7 point 2): no two versions of one pack (`artifactType`, `id`) may have
     * overlapping effective intervals. An absent `effectiveUntil` is infinite; intervals are compared by
     * their exclusive end, so `v1 until X` followed by `v2 from X` is valid. Returns null when consistent.
     */
    fun verifySet(artifacts: Collection<GovernedArtifact<*>>): GovernedVerification.Refused? {
        artifacts.groupBy { it.artifactType to it.id }.forEach { (pack, versions) ->
            val ordered = versions.sortedBy { it.effectiveFrom }
            ordered.zipWithNext().forEach { (older, newer) ->
                val end = older.effectiveUntil?.exclusiveEnd()
                if (end == null || end > newer.effectiveFrom) {
                    return refuse(
                        GovernedRefusal.PACK_VERSION_OVERLAP,
                        "${pack.first}/${pack.second} v${older.version} overlaps v${newer.version}",
                    )
                }
            }
        }
        return null
    }

    /** Recomputes the content hash with the artefact's own profile; null when it matches. */
    private fun checkContent(artifact: GovernedArtifact<*>, profile: HashProfile): GovernedVerification.Refused? {
        val recomputed = try {
            profile.hash(artifact.payload)
        } catch (e: JcsLimitExceeded) {
            val reason = if (e.limit == JcsLimit.INVALID_UTF8) {
                GovernedRefusal.PAYLOAD_NOT_CANONICALISABLE
            } else {
                GovernedRefusal.PAYLOAD_LIMIT_EXCEEDED
            }
            return refuse(reason, e.limit.code)
        } catch (e: IllegalArgumentException) {
            return refuse(GovernedRefusal.PAYLOAD_NOT_CANONICALISABLE, e.message ?: "payload outside the profile")
        }
        return if (recomputed == artifact.contentHash) {
            null
        } else {
            refuse(GovernedRefusal.CONTENT_HASH_MISMATCH, "payload hashes to $recomputed")
        }
    }

    /**
     * A declared `approvalPolicy` must be satisfied by an approval recorded under that same policy.
     * An artefact that declares no policy is not checked here (maker != checker is enforced on
     * construction of [ArtifactApproval] regardless).
     */
    private fun checkApproval(artifact: GovernedArtifact<*>): GovernedVerification.Refused? {
        val policy = artifact.approvalPolicy ?: return null
        val approval = artifact.approval
            ?: return refuse(GovernedRefusal.APPROVAL_MISSING, "approval policy '$policy' declared, no approval")
        return if (approval.policyRef == policy) {
            null
        } else {
            refuse(
                GovernedRefusal.APPROVAL_POLICY_MISMATCH,
                "approved under '${approval.policyRef}', declared '$policy'",
            )
        }
    }

    private fun refuse(reason: GovernedRefusal, detail: String) = GovernedVerification.Refused(reason, detail)
}
