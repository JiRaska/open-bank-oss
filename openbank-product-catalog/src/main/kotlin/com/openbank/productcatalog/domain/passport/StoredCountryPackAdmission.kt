// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackSnapshots
import com.openbank.libs.market.MarketKey
import com.openbank.libs.util.Hex
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** The complete persisted evidence, including metadata which is not part of the signed snapshot. */
data class StoredCountryPack(
    val market: MarketKey,
    val digest: String,
    val snapshot: String,
    val proposedBy: UUID,
    val approvedBy: UUID?,
    val approvedSnapshotHash: String?,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val signatureKeyId: String?,
    val signatureAlgorithm: String?,
    val signatureValue: String?,
    val signingInputProfile: String?,
    val packReferencesVerified: Boolean,
)

/**
 * Runtime admission of persisted evidence. Raw SHA-256 is only a tamper check; admission also
 * reconstructs the exact canonical manifest and repeats registry, governed-digest and signature
 * verification. SQL metadata is checked against the signed object rather than trusted as a boolean.
 */
class StoredCountryPackAdmission(private val admission: CountryPackAdmission) {
    fun verify(record: StoredCountryPack, expectedMarket: MarketKey, expectedDigest: String, at: Instant): Boolean =
        runCatching {
            require(record.approvedBy != null && record.approvedBy != record.proposedBy)
            require(record.market == expectedMarket && record.digest == expectedDigest)
            require(record.packReferencesVerified)
            require(record.effectiveFrom <= at && (record.effectiveUntil == null || record.effectiveUntil > at))
            val actualSnapshotHash = Hex.lower(
                MessageDigest.getInstance("SHA-256").digest(record.snapshot.toByteArray(Charsets.UTF_8)),
            )
            require(
                MessageDigest.isEqual(
                    actualSnapshotHash.toByteArray(Charsets.US_ASCII),
                    record.approvedSnapshotHash?.toByteArray(Charsets.US_ASCII),
                ),
            )
            val manifest = CountryPackSnapshots.parse(record.snapshot)
            require(String(CanonicalPackHash.canonicalBytes(manifest), Charsets.UTF_8) == record.snapshot)
            require(manifest.market == expectedMarket && manifest.digest() == expectedDigest)
            require(manifest.envelope.effectiveFrom == record.effectiveFrom)
            require(manifest.envelope.effectiveUntil == record.effectiveUntil)
            val signature = requireNotNull(manifest.signature)
            require(signature.keyId == record.signatureKeyId)
            require(signature.algorithm == record.signatureAlgorithm)
            require(signature.value == record.signatureValue)
            require(signature.signingInputProfile == record.signingInputProfile)
            admission.verify(manifest, expectedDigest, at)
        }.isSuccess
}
