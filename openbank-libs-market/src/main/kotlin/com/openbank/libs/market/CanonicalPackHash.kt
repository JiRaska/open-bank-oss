// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import com.openbank.libs.governed.Jcs

/** Detached signature is persisted with the snapshot but is deliberately outside its envelopeHash. */
private fun signatureValue(signature: com.openbank.libs.governed.ArtifactSignature?) = signature?.let {
    linkedMapOf(
        "algorithm" to it.algorithm,
        "keyId" to it.keyId,
        "signingInputProfile" to it.signingInputProfile,
        "value" to it.value,
    )
}

/**
 * Canonical forms of a [CountryPackManifest]. [canonicalBytes] is the persisted RFC 8785 snapshot the
 * strict parser reads back; [payloadValue] is the governed payload hashed into `contentHash`. The
 * identity of a manifest is never a hash of the snapshot: it is [CountryPackManifest.digest], the
 * governed `envelopeHash`.
 */
object CanonicalPackHash {
    fun canonicalBytes(manifest: CountryPackManifest): ByteArray = Jcs.canonicalBytes(
        linkedMapOf(
            "content" to manifest.content,
            "envelope" to envelopeValue(manifest.envelope),
            "market" to marketValue(manifest.market),
            "packs" to packsValue(manifest.packs),
            "signature" to signatureValue(manifest.signature),
        ),
    )

    /** Everything the envelope does not carry itself, including every pack reference (D7 point 4). */
    fun payloadValue(manifest: CountryPackManifest): Map<String, Any?> = linkedMapOf(
        "compatibility" to compatibilityValue(manifest.envelope.compatibility),
        "content" to manifest.content,
        "evidence" to
            manifest.envelope.evidence.map {
                linkedMapOf(
                    "evidenceRef" to it.evidenceRef,
                    "requirement" to it.requirement,
                )
            },
        "market" to marketValue(manifest.market),
        "owners" to manifest.envelope.owners.map { linkedMapOf("ownerId" to it.ownerId, "role" to it.role) },
        "packs" to packsValue(manifest.packs),
        "requiredControls" to manifest.envelope.requiredControls,
        "sources" to sourcesValue(manifest.envelope.sources),
    )

    fun digest(manifest: CountryPackManifest): String = manifest.digest()

    private fun envelopeValue(envelope: CountryPackEnvelope) = linkedMapOf(
        "compatibility" to compatibilityValue(envelope.compatibility),
        "effectiveFrom" to envelope.effectiveFrom.toString(),
        "effectiveUntil" to envelope.effectiveUntil?.toString(),
        "evidence" to
            envelope.evidence.map { linkedMapOf("evidenceRef" to it.evidenceRef, "requirement" to it.requirement) },
        "owners" to envelope.owners.map { linkedMapOf("ownerId" to it.ownerId, "role" to it.role) },
        "requiredControls" to envelope.requiredControls,
        "schemaVersion" to envelope.schemaVersion,
        "sources" to sourcesValue(envelope.sources),
        "version" to envelope.version,
    )

    private fun compatibilityValue(c: CountryPackCompatibility) =
        linkedMapOf("maxSchemaVersion" to c.maxSchemaVersion, "minSchemaVersion" to c.minSchemaVersion)

    private fun sourcesValue(sources: List<CountryPackSource>) = sources.map {
        linkedMapOf(
            "applicableFrom" to it.applicableFrom.toString(),
            "applicableUntil" to it.applicableUntil?.toString(),
            "reference" to it.reference,
            "reviewedOn" to it.reviewedOn.toString(),
        )
    }

    private fun marketValue(market: MarketKey) = linkedMapOf(
        "bankId" to market.bankId.toString(),
        "channel" to market.channel,
        "customerSegment" to market.customerSegment,
        "establishmentId" to market.establishmentId.toString(),
        "hostCountry" to market.hostCountry.code,
        "mode" to market.mode.name,
        "offeringId" to market.offeringId.toString(),
    )

    private fun packsValue(packs: List<PackReference>) =
        packs.sortedWith(compareBy(PackReference::packId, PackReference::version)).map {
            linkedMapOf("envelopeHash" to it.envelopeHash, "packId" to it.packId, "version" to it.version)
        }
}
