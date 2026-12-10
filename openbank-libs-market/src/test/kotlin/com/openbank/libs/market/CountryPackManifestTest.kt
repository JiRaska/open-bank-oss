// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class CountryPackManifestTest {
    private val market = MarketKey(
        UUID.fromString("00000000-0000-0000-0000-000000000001"),
        UUID.fromString("00000000-0000-0000-0000-000000000002"),
        "CZ",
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
            linkedMapOf("z" to 1.0, "a" to "Příliš žluťoučký kůň", "unicode" to "e\u0301"),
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
        )
        val reordered = CountryPackManifest(
            market,
            listOf(PackReference("a", "1", "a".repeat(64)), PackReference("b", "1", "b".repeat(64))),
            linkedMapOf("a" to 2, "z" to 1),
        )
        assertEquals(first.digest(), reordered.digest())
        assertNotEquals(first.digest(), reordered.copy(content = mapOf("a" to 3, "z" to 1)).digest())
    }

    @Test
    fun `unicode is not normalized and unsafe numbers are rejected`() {
        val composed = CountryPackManifest(market, emptyList(), mapOf("key" to "\u00e9"))
        val decomposed = CountryPackManifest(market, emptyList(), mapOf("key" to "e\u0301"))
        assertNotEquals(composed.digest(), decomposed.digest())
        assertThrows(IllegalArgumentException::class.java) {
            CountryPackManifest(market, emptyList(), mapOf("amount" to java.math.BigDecimal("0.10"))).digest()
        }
    }

    @Test
    fun `effective selection requires exact market and pack scope`() {
        val pack = PackReference("cz-core", "1", "a".repeat(64))
        val selection = EffectivePackSelection(market, listOf(pack))
        assertEquals(selection, selection)
        assertThrows(IllegalArgumentException::class.java) {
            selection.requireExactScope(market.copy(hostCountry = "DE"), listOf(pack))
        }
        assertThrows(IllegalArgumentException::class.java) {
            selection.requireExactScope(market, listOf(pack.copy(version = "2")))
        }
    }

    private companion object {
        // Independently generated from the RFC 8785 UTF-8 document using Python hashlib.sha256.
        const val EXPECTED_INDEPENDENT_DIGEST =
            "829679e6aa3f352e2056e06c7122b33cb6add11b85e833f9477cb33ec924bf63"
    }
}
