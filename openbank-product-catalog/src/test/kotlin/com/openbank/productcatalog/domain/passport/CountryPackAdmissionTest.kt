// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.market.PackReference
import com.openbank.productcatalog.CountryPackFixtureScope
import com.openbank.productcatalog.canonicalCountryPack
import com.openbank.productcatalog.infrastructure.signing.JcaCountryPackSignatureVerifier
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

class CountryPackAdmissionTest {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val unsigned = canonicalCountryPack(
        CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = UUID.randomUUID()),
    ).manifest.copy(signature = null)
    private val knownPack = unsigned.packs.single()
    private val verifier = JcaCountryPackSignatureVerifier(mapOf(KEY_ID to keys.public))
    private val clock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `a trusted Ed25519 signature over the governed envelope hash is accepted`() {
        val admission = CountryPackAdmission(verifier, registry(knownPack), clock)
        assertDoesNotThrow { admission.verify(signed(unsigned, keys)) }
    }

    @Test
    fun `an unsigned manifest is refused`() {
        val admission = CountryPackAdmission(verifier, registry(knownPack), clock)
        assertThrows(IllegalArgumentException::class.java) { admission.verify(unsigned) }
    }

    @Test
    fun `a signature from an untrusted key is refused`() {
        val attacker = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val admission = CountryPackAdmission(verifier, registry(knownPack), clock)
        assertThrows(IllegalArgumentException::class.java) { admission.verify(signed(unsigned, attacker)) }
    }

    @Test
    fun `a bad signature under the trusted key id is refused`() {
        val attacker = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val forged = signed(
            unsigned,
            attacker,
        ).copy(signature = signed(unsigned, attacker).signature!!.copy(keyId = KEY_ID))
        val admission = CountryPackAdmission(verifier, registry(knownPack), clock)
        assertThrows(IllegalArgumentException::class.java) { admission.verify(forged) }
    }

    @Test
    fun `an unknown pack reference is refused even with a valid manifest signature`() {
        val unknown = PackReference("unknown", "1.0.0", "b".repeat(64))
        val manifest = unsigned.copy(packs = listOf(unknown))
        val admission = CountryPackAdmission(verifier, registry(knownPack), clock)
        assertThrows(IllegalArgumentException::class.java) { admission.verify(signed(manifest, keys)) }
    }

    private fun registry(known: PackReference) = CountryPackRegistry { it == known }

    private fun signed(manifest: com.openbank.libs.market.CountryPackManifest, keyPair: KeyPair) = manifest.copy(
        signature = ArtifactSignature(
            keyId = KEY_ID,
            algorithm = "Ed25519",
            value = Signature.getInstance("Ed25519").run {
                initSign(keyPair.private)
                update(manifest.signingHash().toByteArray(Charsets.UTF_8))
                Base64.getEncoder().encodeToString(sign())
            },
        ),
    )

    private companion object {
        const val KEY_ID = "product-ir-publish"
    }
}
