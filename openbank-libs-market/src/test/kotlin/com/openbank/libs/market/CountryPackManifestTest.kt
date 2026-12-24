// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import com.openbank.libs.governed.ArtifactSignature
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class CountryPackManifestTest {
    private val market = MarketKey(
        UUID.fromString("00000000-0000-0000-0000-000000000001"),
        UUID.fromString("00000000-0000-0000-0000-000000000002"),
        MarketCountry("CZ"),
        PassportMode.FOS,
        UUID.fromString("00000000-0000-0000-0000-000000000003"),
        "ONLINE",
        "RETAIL",
    )

    @Test
    fun `matches independent RFC 8785 SHA-256 vector`() {
        val manifest = CountryPackManifest(
            market,
            listOf(PackReference("cz-core", "1.0.0", "a".repeat(64))),
            linkedMapOf("z" to 1, "a" to "Příliš žluťoučký kůň", "unicode" to "e\u0301"),
            testEnvelope(),
            TEST_SIGNATURE,
        )

        assertEquals(EXPECTED_INDEPENDENT_DIGEST, CanonicalPackHash.digest(manifest))
        assertEquals(EXPECTED_INDEPENDENT_DIGEST, manifest.digest())
    }

    @Test
    fun `serialization order does not change digest but content tamper does`() {
        val first = CountryPackManifest(
            market,
            listOf(PackReference("b", "1", "b".repeat(64)), PackReference("a", "1", "a".repeat(64))),
            linkedMapOf("z" to 1, "a" to 2),
            testEnvelope(),
            TEST_SIGNATURE,
        )
        val reordered = CountryPackManifest(
            market,
            listOf(PackReference("a", "1", "a".repeat(64)), PackReference("b", "1", "b".repeat(64))),
            linkedMapOf("a" to 2, "z" to 1),
            testEnvelope(),
            TEST_SIGNATURE,
        )
        assertEquals(first.digest(), reordered.digest())
        assertNotEquals(first.digest(), reordered.copy(content = mapOf("a" to 3, "z" to 1)).digest())
    }

    @Test
    fun `unicode is not normalized and unsafe numbers are rejected`() {
        val composed =
            CountryPackManifest(market, emptyList(), mapOf("key" to "\u00e9"), testEnvelope(), TEST_SIGNATURE)
        val decomposed =
            CountryPackManifest(market, emptyList(), mapOf("key" to "e\u0301"), testEnvelope(), TEST_SIGNATURE)
        assertNotEquals(composed.digest(), decomposed.digest())
        assertThrows(IllegalArgumentException::class.java) {
            CountryPackManifest(
                market,
                emptyList(),
                mapOf("amount" to java.math.BigDecimal("0.10")),
                testEnvelope(),
            ).digest()
        }
    }

    @Test
    fun `snapshot reconstruction is typed and rejects noncanonical or unknown envelope data`() {
        val manifest =
            CountryPackManifest(market, emptyList(), mapOf("jurisdiction" to "CZ"), testEnvelope(), TEST_SIGNATURE)
        val canonical = String(CanonicalPackHash.canonicalBytes(manifest), Charsets.UTF_8)
        assertEquals(manifest, CountryPackSnapshots.parse(canonical))
        assertThrows(IllegalArgumentException::class.java) {
            CountryPackSnapshots.parse(canonical.replace("\"content\":", " \"content\":"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CountryPackSnapshots.parse(
                canonical.replace("\"effectiveFrom\":", "\"contentHash\":null,\"effectiveFrom\":"),
            )
        }
    }

    @Test
    fun `digest is the governed envelopeHash under governed-rfc8785-v1`() {
        val manifest =
            CountryPackManifest(market, emptyList(), mapOf("jurisdiction" to "CZ"), testEnvelope(), TEST_SIGNATURE)
        val governed = manifest.governed()
        assertEquals(com.openbank.libs.governed.Rfc8785HashProfile.ID, governed.hashProfile)
        assertEquals(governed.envelopeHash(), manifest.digest())
        assertEquals(emptyList<Any>(), governed.dependencies, "references live in the payload, never in dependencies")
        assertNotEquals(manifest.digest(), manifest.copy(envelope = testEnvelope().copy(version = 2)).digest())
    }

    @Test
    fun `two versions of one pack id are refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            CountryPackManifest(
                market,
                listOf(
                    PackReference("cz-core", "1.0.0", "a".repeat(64)),
                    PackReference("cz-core", "2.0.0", "b".repeat(64)),
                ),
                emptyMap(),
                testEnvelope(),
            )
        }
    }

    @Test
    fun `effective selection requires exact market and pack scope`() {
        val pack = PackReference("cz-core", "1", "a".repeat(64))
        val selection = EffectivePackSelection(market, listOf(pack))
        assertEquals(selection, selection)
        assertThrows(IllegalArgumentException::class.java) {
            selection.requireExactScope(market.copy(hostCountry = MarketCountry("DE")), listOf(pack))
        }
        assertThrows(IllegalArgumentException::class.java) {
            selection.requireExactScope(market, listOf(pack.copy(version = "2")))
        }
    }

    private companion object {
        fun testEnvelope() = CountryPackEnvelope(
            schemaVersion = "1.0.0",
            effectiveFrom = java.time.Instant.parse("2026-01-01T00:00:00Z"),
            effectiveUntil = null,
            version = 1,
            sources = listOf(
                CountryPackSource(
                    "internal://country-packs/cz",
                    java.time.LocalDate.parse("2026-01-01"),
                    java.time.LocalDate.parse("2026-01-01"),
                    null,
                ),
            ),
            owners = listOf(CountryPackOwner("compliance", "ACCOUNTABLE")),
            requiredControls = listOf("identity-verification"),
            compatibility = CountryPackCompatibility("1.0.0", "1.x"),
            evidence = listOf(CountryPackEvidence("passport-notification", "internal://evidence/cz")),
        )

        val TEST_SIGNATURE = ArtifactSignature("hash-test", "Ed25519", "AA==")

        // Independently generated: Python hashlib.sha256 over the RFC 8785 payload (contentHash), then over the
        // governed-envelope-v1 canonical envelope (envelopeHash). Golden: never edit, only add.
        const val EXPECTED_INDEPENDENT_DIGEST =
            "72555aa6892589d62b6a22c949b0ea843b2146db3f2404c8f68a56b162610763"
    }
}
