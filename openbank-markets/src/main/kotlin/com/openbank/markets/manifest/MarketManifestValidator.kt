// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.markets.manifest

import com.openbank.libs.governed.ArtifactRef
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.HashProfileRegistry
import com.openbank.libs.governed.Rfc8785HashProfile

/**
 * PORT: recomputes a referenced pack's hash with THAT family's own algorithm (never with
 * `governed-rfc8785-v1`), or answers null when the artefact is not resolvable here. An in-repo
 * adapter lives in the tests; activation supplies the catalogue-backed one.
 */
fun interface PackHashResolver {
    fun resolve(ref: ArtifactRef): String?

    companion object {
        val NONE = PackHashResolver { null }
    }
}

/** Stable refusal codes; [code] is the wire/audit form and never changes once released. */
enum class ManifestRefusal(val code: String) {
    MALFORMED("market.manifest_malformed"),
    WRONG_ARTIFACT_TYPE("market.wrong_artifact_type"),
    UNKNOWN_HASH_PROFILE("market.unknown_hash_profile"),
    CONTENT_HASH_MISMATCH("market.content_hash_mismatch"),
    DUPLICATE_REF("market.duplicate_ref"),
    REF_HASH_MISMATCH("market.ref_hash_mismatch"),
    LAYER_ORDER("market.layer_order"),
    AXES_WIDENED("market.axes_widened"),
}

data class ManifestFinding(val refusal: ManifestRefusal, val detail: String)

sealed interface ManifestValidation {
    /** [packSetDigest] is the manifest's `envelopeHash`; [unresolved] were not checkable in this context. */
    data class Accepted(val packSetDigest: String, val unresolved: List<ArtifactRef>) : ManifestValidation

    data class Refused(val findings: List<ManifestFinding>) : ManifestValidation
}

/**
 * Declarative validation of a [MarketManifest] artefact (ADR-0394 D2, D7). It reads no clock and
 * interprets nothing; signature, activity and range checks stay with activation
 * ([com.openbank.libs.governed.GovernedArtifactVerifier]). Every finding is collected, none thrown.
 */
class MarketManifestValidator(
    private val manifestProfiles: HashProfileRegistry = HashProfileRegistry.governedDefault(),
    private val packProfiles: Set<String> = KNOWN_PACK_PROFILES,
    private val resolver: PackHashResolver = PackHashResolver.NONE,
) {
    fun validate(artifact: GovernedArtifact<MarketManifest>): ManifestValidation {
        val findings = mutableListOf<ManifestFinding>()
        val unresolved = mutableListOf<ArtifactRef>()
        checkEnvelope(artifact, findings)
        checkRefs(artifact.payload.packs, findings, unresolved)
        checkNarrowing(artifact.payload.layers, findings)
        if (findings.isNotEmpty()) return ManifestValidation.Refused(findings)
        return try {
            ManifestValidation.Accepted(artifact.envelopeHash(), unresolved)
        } catch (e: IllegalArgumentException) {
            ManifestValidation.Refused(listOf(malformed(e, "envelope")))
        }
    }

    private fun checkEnvelope(artifact: GovernedArtifact<MarketManifest>, out: MutableList<ManifestFinding>) {
        if (artifact.artifactType != MarketManifest.ARTIFACT_TYPE) {
            out += ManifestFinding(ManifestRefusal.WRONG_ARTIFACT_TYPE, artifact.artifactType)
        }
        val profile = manifestProfiles.find(artifact.hashProfile)
        if (profile == null) {
            out += ManifestFinding(ManifestRefusal.UNKNOWN_HASH_PROFILE, "manifest profile '${artifact.hashProfile}'")
            return
        }
        val recomputed = try {
            profile.hash(artifact.payload)
        } catch (e: IllegalArgumentException) {
            out += malformed(e, "payload")
            return
        }
        if (recomputed != artifact.contentHash) {
            out += ManifestFinding(ManifestRefusal.CONTENT_HASH_MISMATCH, "payload hashes to $recomputed")
        }
    }

    private fun checkRefs(
        refs: List<ArtifactRef>,
        out: MutableList<ManifestFinding>,
        unresolved: MutableList<ArtifactRef>,
    ) {
        // One artefact identity per bill of materials: two versions of one pack would leave
        // "which one governs" to the reader, so a repeated (artifactType, id) is refused too.
        refs.groupBy { it.artifactType to it.id }.filterValues { it.size > 1 }.keys.forEach { (type, id) ->
            out += ManifestFinding(ManifestRefusal.DUPLICATE_REF, "$type/$id is referenced more than once")
        }
        refs.forEach { ref ->
            if (ref.hashProfile !in packProfiles) {
                out += ManifestFinding(ManifestRefusal.UNKNOWN_HASH_PROFILE, "${ref.label()} uses '${ref.hashProfile}'")
                return@forEach
            }
            when (val actual = resolver.resolve(ref)) {
                null -> unresolved += ref
                ref.contentHash -> Unit
                else -> out += ManifestFinding(ManifestRefusal.REF_HASH_MISMATCH, "${ref.label()} resolves to $actual")
            }
        }
    }

    private fun checkNarrowing(layers: List<LayerAxes>, out: MutableList<ManifestFinding>) {
        layers.zipWithNext().forEach { (outer, inner) ->
            if (inner.layer <= outer.layer) {
                out += ManifestFinding(ManifestRefusal.LAYER_ORDER, "${inner.layer} follows ${outer.layer}")
                return@forEach
            }
            val widenedModels = inner.operatingModels - outer.operatingModels
            val widenedDistribution = inner.distributionArrangements - outer.distributionArrangements
            if (widenedModels.isNotEmpty() || widenedDistribution.isNotEmpty()) {
                out += ManifestFinding(
                    ManifestRefusal.AXES_WIDENED,
                    "${inner.layer} adds ${widenedModels + widenedDistribution} beyond ${outer.layer}",
                )
            }
        }
    }

    private fun malformed(e: IllegalArgumentException, part: String) =
        ManifestFinding(ManifestRefusal.MALFORMED, e.message ?: "$part is outside the canonical profile")

    private fun ArtifactRef.label() = "$artifactType/$id@v$version"

    companion object {
        /** Product IR revision hash (ADR-0352 §4), as named by the envelope adoption tests. */
        const val PRODUCT_IR_PROFILE = "product-ir-canonical-v1"

        /** Credit compliance pack `contentHash` (ADR-0212), `CompliancePackCompiler` canonical form. */
        const val CREDIT_COMPLIANCE_PROFILE = "credit-compliance-pack-v1"

        val KNOWN_PACK_PROFILES: Set<String> =
            setOf(Rfc8785HashProfile.ID, PRODUCT_IR_PROFILE, CREDIT_COMPLIANCE_PROFILE)
    }
}
