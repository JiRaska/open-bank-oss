// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import com.openbank.libs.governed.ArtifactSignature
import java.time.Instant
import java.time.LocalDate

/** Shared ADR-0380 C5 conformance input; both catalogue and account tests consume this fixture. */
object CountryPackConformanceFixtures {
    private const val DIGEST_HEX_LENGTH = 64

    fun manifest(market: MarketKey): CountryPackManifest = CountryPackManifest(
        market = market,
        packs = listOf(PackReference("core", "1.0.0", "a".repeat(DIGEST_HEX_LENGTH))),
        content = mapOf("jurisdiction" to market.hostCountry.code, "notification" to "NBS-2026-1"),
        envelope = CountryPackEnvelope(
            schemaVersion = "1.0.0",
            effectiveFrom = Instant.parse("2026-01-01T00:00:00Z"),
            effectiveUntil = null,
            version = 1,
            sources = listOf(
                CountryPackSource(
                    reference = "internal://country-packs/conformance",
                    reviewedOn = LocalDate.parse("2026-01-01"),
                    applicableFrom = LocalDate.parse("2026-01-01"),
                    applicableUntil = null,
                ),
            ),
            owners = listOf(CountryPackOwner("compliance", "ACCOUNTABLE")),
            requiredControls = listOf("identity-verification"),
            compatibility = CountryPackCompatibility("1.0.0", "1.x"),
            evidence = listOf(
                CountryPackEvidence("passport-notification", "internal://evidence/conformance"),
            ),
        ),
        signature = ArtifactSignature("conformance-signer", "Ed25519", "AA=="),
    )
}
