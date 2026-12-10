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
            "market" to linkedMapOf(
                "bankId" to manifest.market.bankId.toString(),
                "channel" to manifest.market.channel,
                "customerSegment" to manifest.market.customerSegment,
                "establishmentId" to manifest.market.establishmentId.toString(),
                "hostCountry" to manifest.market.hostCountry,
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
