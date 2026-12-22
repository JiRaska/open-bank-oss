// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.governed.EffectiveUntil
import com.openbank.libs.governed.EndSemantics
import com.openbank.libs.governed.GovernedArtifact
import com.openbank.libs.governed.GovernedPayload
import com.openbank.libs.governed.Rfc8785HashProfile

/**
 * A market manifest: one exact market scope plus the governed packs it relies on (ADR-0394 D7 bill
 * of materials). Its identity is the [GovernedArtifact] `envelopeHash` under `governed-rfc8785-v1`;
 * every cross-artefact reference lives in the payload, so it is covered by `contentHash`.
 */
data class CountryPackManifest(
    val market: MarketKey,
    val packs: List<PackReference>,
    val content: Map<String, Any?>,
    val envelope: CountryPackEnvelope,
    val signature: ArtifactSignature? = null,
) {
    init {
        // A manifest carries no per-reference effective interval, so two versions of one pack can never
        // be told apart at admission time: one packId, one version (ADR-0394 D7 invariant 2).
        require(packs.map { it.packId }.distinct().size == packs.size) { "a pack may be referenced only once" }
    }

    fun governed(): GovernedArtifact<GovernedPayload> = unsignedGoverned().copy(
        signature = requireNotNull(signature) { "country-pack manifest must be signed" },
    )

    /** The exact lower-case hex envelopeHash supplied to the publish-path signer. */
    fun signingHash(): String = unsignedGoverned().envelopeHash()

    /** The pack-set digest a passport grant pins: the signed governed `envelopeHash`. */
    fun digest(): String = governed().envelopeHash()

    private fun unsignedGoverned(): GovernedArtifact<GovernedPayload> {
        val payload = GovernedPayload { CanonicalPackHash.payloadValue(this) }
        return GovernedArtifact(
            artifactType = ARTIFACT_TYPE,
            id = artifactId(market),
            version = envelope.version,
            effectiveFrom = envelope.effectiveFrom,
            contentHash = Rfc8785HashProfile.hash(payload),
            hashProfile = Rfc8785HashProfile.ID,
            payload = payload,
            effectiveUntil = envelope.effectiveUntil?.let { EffectiveUntil.AtInstant(it, EndSemantics.EXCLUSIVE) },
            schemaRef = "$ARTIFACT_TYPE/${envelope.schemaVersion}",
            legalSources = envelope.sources.map { it.reference }.distinct(),
        )
    }

    companion object {
        const val ARTIFACT_TYPE = "country-pack-manifest"

        fun artifactId(market: MarketKey): String = listOf(
            market.bankId,
            market.establishmentId,
            market.hostCountry.code,
            market.mode.name,
            market.offeringId,
            market.channel,
            market.customerSegment,
        ).joinToString(":", prefix = "country-pack:")
    }
}
