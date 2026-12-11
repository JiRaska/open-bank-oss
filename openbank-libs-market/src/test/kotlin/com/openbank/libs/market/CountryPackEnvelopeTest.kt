// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class CountryPackEnvelopeTest {
    private val market = MarketKey(
        UUID.randomUUID(),
        UUID.randomUUID(),
        MarketCountry("SK"),
        PassportMode.FOS,
        UUID.randomUUID(),
        "WEB",
        "RETAIL",
    )

    @Test
    fun `ADR-0380 envelope is typed and fails closed`() {
        val manifest = CountryPackManifest(market, emptyList(), emptyMap(), envelope())
        org.junit.jupiter.api.Assertions.assertEquals("1.0.0", manifest.envelope.schemaVersion)
        assertThrows(IllegalArgumentException::class.java) { envelope(requiredControls = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { envelope(owners = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { envelope(sources = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { envelope(evidence = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { envelope(contentHash = "not-a-hash") }
        assertThrows(IllegalArgumentException::class.java) {
            envelope(effectiveFrom = Instant.parse("2027-01-01T00:00:00Z"))
        }
    }

    @Test
    fun `exact selection rejects duplicate requested or selected packs`() {
        val pack = PackReference("identity", "1", "a".repeat(64))
        val selection = EffectivePackSelection(market, listOf(pack, pack))
        assertThrows(IllegalArgumentException::class.java) {
            EffectivePackSelection(market, listOf(pack)).requireExactScope(market, listOf(pack, pack))
        }
        assertThrows(IllegalArgumentException::class.java) {
            selection.requireExactScope(market, listOf(pack))
        }
    }

    private fun envelope(
        requiredControls: List<String> = listOf("identity-verification"),
        owners: List<CountryPackOwner> = listOf(CountryPackOwner("compliance", "ACCOUNTABLE")),
        sources: List<CountryPackSource> = listOf(
            CountryPackSource(
                "internal://country-packs/sk",
                LocalDate.parse("2026-01-01"),
                LocalDate.parse("2026-01-01"),
                null,
            ),
        ),
        evidence: List<CountryPackEvidence> = listOf(
            CountryPackEvidence("passport-notification", "internal://evidence/sk"),
        ),
        contentHash: String = "b".repeat(64),
        effectiveFrom: Instant = Instant.parse("2026-01-01T00:00:00Z"),
    ) = CountryPackEnvelope(
        schemaVersion = "1.0.0",
        effectiveFrom = effectiveFrom,
        effectiveUntil = Instant.parse("2026-12-31T23:59:59Z"),
        contentHash = contentHash,
        sources = sources,
        owners = owners,
        requiredControls = requiredControls,
        compatibility = CountryPackCompatibility("1.0.0", "1.x"),
        evidence = evidence,
    )
}
