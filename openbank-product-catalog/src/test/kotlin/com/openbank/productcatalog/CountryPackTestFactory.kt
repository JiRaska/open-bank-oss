// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.governed.JcsParser
import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackCompatibility
import com.openbank.libs.market.CountryPackEnvelope
import com.openbank.libs.market.CountryPackEvidence
import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.CountryPackOwner
import com.openbank.libs.market.CountryPackSource
import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PackReference
import com.openbank.libs.market.PassportMode
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

data class CountryPackFixtureScope(
    val bank: UUID,
    val establishment: UUID,
    val country: String = "SK",
    val mode: String = "FOS",
    val offering: UUID,
    val channel: String = "WEB",
    val segment: String = "RETAIL",
)

data class CanonicalCountryPackFixture(val manifest: CountryPackManifest) {
    val digest: String = manifest.digest()
    val snapshot: String = String(CanonicalPackHash.canonicalBytes(manifest), Charsets.UTF_8)

    @Suppress("UNCHECKED_CAST")
    fun request(): Map<String, Any?> {
        val root = JcsParser.parse(snapshot) as Map<String, Any?>
        val market = root.getValue("market") as Map<String, Any?>
        return market +
            mapOf(
                "packs" to root.getValue("packs"),
                "content" to root.getValue("content"),
                "envelope" to root.getValue("envelope"),
            )
    }
}

fun canonicalCountryPack(
    scope: CountryPackFixtureScope,
    effectiveFrom: Instant = Instant.parse("2026-01-01T00:00:00Z"),
    effectiveUntil: Instant? = null,
): CanonicalCountryPackFixture = CanonicalCountryPackFixture(
    CountryPackManifest(
        market = MarketKey(
            scope.bank,
            scope.establishment,
            MarketCountry(scope.country),
            PassportMode.valueOf(scope.mode),
            scope.offering,
            scope.channel,
            scope.segment,
        ),
        packs = listOf(PackReference("sk-core", "1.0.0", "a".repeat(64))),
        content = mapOf("jurisdiction" to scope.country, "notification" to "NBS-2026-1"),
        envelope = CountryPackEnvelope(
            schemaVersion = "1.0.0",
            effectiveFrom = effectiveFrom,
            effectiveUntil = effectiveUntil,
            version = 1,
            sources = listOf(
                CountryPackSource(
                    reference = "internal://country-packs/sk/nbs-2026-1",
                    reviewedOn = LocalDate.parse("2026-01-01"),
                    applicableFrom = LocalDate.parse("2026-01-01"),
                    applicableUntil = null,
                ),
            ),
            owners = listOf(CountryPackOwner("compliance-sk", "ACCOUNTABLE")),
            requiredControls = listOf("identity-verification"),
            compatibility = CountryPackCompatibility("1.0.0", "1.x"),
            evidence = listOf(CountryPackEvidence("passport-notification", "internal://evidence/sk/nbs-2026-1")),
        ),
    ),
)

fun insertApprovedCountryPack(
    connection: Connection,
    id: UUID,
    fixture: CanonicalCountryPackFixture,
    maker: UUID,
    checker: UUID = UUID.randomUUID(),
    approved: Boolean = true,
    snapshot: String = fixture.snapshot,
) {
    val market = fixture.manifest.market
    connection.prepareStatement(
        """
        INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id,
            channel, customer_segment, digest, snapshot, proposed_by, approved_by, approved_at,
            effective_from, effective_until)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? THEN CURRENT_TIMESTAMP END, ?, ?)
        """.trimIndent(),
    ).use { statement ->
        listOf(
            id, market.bankId, market.establishmentId, market.hostCountry.code, market.mode.name, market.offeringId,
            market.channel, market.customerSegment, fixture.digest, snapshot, maker, if (approved) checker else null,
            approved, fixture.manifest.envelope.effectiveFrom.atOffset(ZoneOffset.UTC),
            fixture.manifest.envelope.effectiveUntil?.atOffset(ZoneOffset.UTC),
        ).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        check(statement.executeUpdate() == 1)
    }
}
