// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.governed.GovernedArtifactVerifier
import com.openbank.libs.governed.GovernedVerification
import com.openbank.libs.governed.HashProfileRegistry
import com.openbank.libs.governed.SignatureVerifier
import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.PackReference
import java.time.Clock
import java.time.Instant

/** Domain-owned lookup; an exact id/version/hash tuple is the ownership proof, never packId alone. */
fun interface CountryPackRegistry {
    fun owns(reference: PackReference): Boolean
}

/** Admission policy shared by proposal, checker approval and exact-scope reads. */
class CountryPackAdmission(
    private val signatures: SignatureVerifier,
    private val registry: CountryPackRegistry,
    private val clock: Clock = Clock.systemUTC(),
) {

    fun verify(manifest: CountryPackManifest, expectedDigest: String? = null, at: Instant? = null) {
        manifest.packs.forEach { reference ->
            require(registry.owns(reference)) {
                "unknown or unowned country-pack reference ${reference.packId}@${reference.version}"
            }
        }
        // A future pack may be proposed and approved, but cannot admit until its own start. An expired
        // pack can never be newly approved. This preserves the existing validity-interval behaviour.
        val verificationTime = maxOf(at ?: Instant.now(clock), manifest.envelope.effectiveFrom)
        val result = GovernedArtifactVerifier.verifyNewPublication(
            manifest.governed(),
            HashProfileRegistry.governedDefault(),
            signatures,
            verificationTime,
            expectedDigest,
        )
        require(result is GovernedVerification.Verified) {
            val refusal = result as GovernedVerification.Refused
            "country-pack manifest refused: ${refusal.reason.code} (${refusal.detail})"
        }
    }
}
