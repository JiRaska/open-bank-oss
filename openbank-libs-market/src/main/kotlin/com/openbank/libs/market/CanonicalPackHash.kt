// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import com.openbank.libs.governed.Jcs
import java.security.MessageDigest

/** RFC 8785 canonical JSON, hashed with SHA-256 and rendered as lowercase hexadecimal. */
object CanonicalPackHash {
    fun canonicalBytes(manifest: CountryPackManifest): ByteArray = Jcs.canonicalBytes(
        linkedMapOf(
            "content" to manifest.content,
            "envelope" to linkedMapOf(
                "compatibility" to linkedMapOf(
                    "maxSchemaVersion" to manifest.envelope.compatibility.maxSchemaVersion,
                    "minSchemaVersion" to manifest.envelope.compatibility.minSchemaVersion,
                ),
                "contentHash" to manifest.envelope.contentHash,
                "effectiveFrom" to manifest.envelope.effectiveFrom.toString(),
                "effectiveUntil" to manifest.envelope.effectiveUntil?.toString(),
                "evidence" to manifest.envelope.evidence.map {
                    linkedMapOf("evidenceRef" to it.evidenceRef, "requirement" to it.requirement)
                },
                "owners" to manifest.envelope.owners.map {
                    linkedMapOf("ownerId" to it.ownerId, "role" to it.role)
                },
                "requiredControls" to manifest.envelope.requiredControls,
                "schemaVersion" to manifest.envelope.schemaVersion,
                "sources" to manifest.envelope.sources.map {
                    linkedMapOf(
                        "applicableFrom" to it.applicableFrom.toString(),
                        "applicableUntil" to it.applicableUntil?.toString(),
                        "reference" to it.reference,
                        "reviewedOn" to it.reviewedOn.toString(),
                    )
                },
            ),
            "market" to linkedMapOf(
                "bankId" to manifest.market.bankId.toString(),
                "channel" to manifest.market.channel,
                "customerSegment" to manifest.market.customerSegment,
                "establishmentId" to manifest.market.establishmentId.toString(),
                "hostCountry" to manifest.market.hostCountry.code,
                "mode" to manifest.market.mode.name,
                "offeringId" to manifest.market.offeringId.toString(),
            ),
            "packs" to manifest.packs.sortedWith(compareBy(PackReference::packId, PackReference::version)).map {
                linkedMapOf("digest" to it.digest, "packId" to it.packId, "version" to it.version)
            },
        ),
    )

    fun digest(manifest: CountryPackManifest): String = digest(canonicalBytes(manifest))

    fun digest(canonicalBytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(canonicalBytes).joinToString("") { "%02x".format(it) }
}
