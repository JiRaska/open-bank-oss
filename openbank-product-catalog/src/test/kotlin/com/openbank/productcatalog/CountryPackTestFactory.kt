// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.governed.JcsParser
import com.openbank.libs.market.CanonicalPackHash
import com.openbank.libs.market.CountryPackConformanceFixtures
import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PassportMode
import com.openbank.productcatalog.domain.passport.CountryPackAdmission
import com.openbank.productcatalog.domain.passport.StoredCountryPack
import com.openbank.productcatalog.domain.passport.StoredCountryPackAdmission
import com.openbank.productcatalog.domain.passport.persistedCountryPackInstant
import com.openbank.productcatalog.infrastructure.signing.JcaCountryPackSignatureVerifier
import java.sql.Connection
import java.time.Instant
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
                "signature" to root.getValue("signature"),
            )
    }
}

fun canonicalCountryPack(
    scope: CountryPackFixtureScope,
    effectiveFrom: Instant = Instant.parse("2026-01-01T00:00:00Z"),
    effectiveUntil: Instant? = null,
): CanonicalCountryPackFixture = CanonicalCountryPackFixture(
    CountryPackConformanceFixtures.manifest(
        MarketKey(
            scope.bank,
            scope.establishment,
            MarketCountry(scope.country),
            PassportMode.valueOf(scope.mode),
            scope.offering,
            scope.channel,
            scope.segment,
        ),
    ).let { fixture ->
        CountryPackTestSigning.sign(
            fixture.copy(
                envelope = fixture.envelope.copy(effectiveFrom = effectiveFrom, effectiveUntil = effectiveUntil),
            ),
        )
    },
)

fun insertApprovedCountryPack(
    connection: Connection,
    id: UUID,
    fixture: CanonicalCountryPackFixture,
    maker: UUID,
    checker: UUID = UUID.randomUUID(),
    approved: Boolean = true,
    snapshot: String = fixture.snapshot,
    digest: String = fixture.digest,
    signatureValue: String = fixture.manifest.signature!!.value,
) {
    val market = fixture.manifest.market
    connection.prepareStatement(
        """
        INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id,
            channel, customer_segment, digest, snapshot, proposed_by, approved_by, approved_at,
            approved_snapshot_hash, effective_from, effective_until, signature_key_id, signature_algorithm,
            signature_value, signing_input_profile, pack_references_verified)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? THEN CURRENT_TIMESTAMP END,
            CASE WHEN ? THEN encode(public.digest(convert_to(?, 'UTF8'), 'sha256'), 'hex') END, ?, ?,
            ?, ?, ?, ?, TRUE)
        """.trimIndent(),
    ).use { statement ->
        listOf(
            id, market.bankId, market.establishmentId, market.hostCountry.code, market.mode.name, market.offeringId,
            market.channel, market.customerSegment, digest, snapshot, maker, if (approved) checker else null,
            approved, approved,
            // Hash the bytes actually stored, including altered bytes in forged-admission fixtures.
            snapshot, persistedCountryPackInstant(fixture.manifest.envelope.effectiveFrom).atOffset(ZoneOffset.UTC),
            fixture.manifest.envelope.effectiveUntil?.let(::persistedCountryPackInstant)?.atOffset(ZoneOffset.UTC),
            fixture.manifest.signature!!.keyId, fixture.manifest.signature!!.algorithm,
            signatureValue, fixture.manifest.signature!!.signingInputProfile,
        ).forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        check(statement.executeUpdate() == 1)
    }
    if (approved) verifyStoredCountryPack(connection, digest)
}

/** Test JDBC paths receive the same capability only after the production evidence validation succeeds. */
fun verifyStoredCountryPack(connection: Connection, digest: String): Boolean {
    val record = connection.prepareStatement(
        """
        SELECT bank_id, establishment_id, host_country, mode, offering_id, channel, customer_segment,
            digest, snapshot, proposed_by, approved_by, approved_snapshot_hash, effective_from, effective_until,
            signature_key_id, signature_algorithm, signature_value, signing_input_profile, pack_references_verified
        FROM country_pack_manifests WHERE digest = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, digest)
        statement.executeQuery().use { result ->
            if (!result.next()) return false
            StoredCountryPack(
                market = MarketKey(
                    result.getObject("bank_id", UUID::class.java),
                    result.getObject("establishment_id", UUID::class.java),
                    MarketCountry(result.getString("host_country").trim()),
                    PassportMode.valueOf(result.getString("mode")),
                    result.getObject("offering_id", UUID::class.java),
                    result.getString("channel"),
                    result.getString("customer_segment"),
                ),
                digest = result.getString("digest"),
                snapshot = result.getString("snapshot"),
                proposedBy = result.getObject("proposed_by", UUID::class.java),
                approvedBy = result.getObject("approved_by", UUID::class.java),
                approvedSnapshotHash = result.getString("approved_snapshot_hash"),
                effectiveFrom = result.getTimestamp("effective_from").toInstant(),
                effectiveUntil = result.getTimestamp("effective_until")?.toInstant(),
                signatureKeyId = result.getString("signature_key_id"),
                signatureAlgorithm = result.getString("signature_algorithm"),
                signatureValue = result.getString("signature_value"),
                signingInputProfile = result.getString("signing_input_profile"),
                packReferencesVerified = result.getBoolean("pack_references_verified"),
            )
        }
    }
    val admission = CountryPackAdmission(
        JcaCountryPackSignatureVerifier(mapOf(CountryPackTestSigning.KEY_ID to CountryPackTestSigning.keys.public)),
        { reference -> reference == CountryPackConformanceFixtures.manifest(record.market).packs.single() },
    )
    // Temporal admission remains the SQL function's decision; this proves the persisted evidence at its start.
    if (!StoredCountryPackAdmission(admission).verify(record, record.market, digest, record.effectiveFrom)) return false
    connection.prepareStatement("SELECT set_config('openbank.catalog.verified_country_pack', ?, false)").use {
        it.setObject(1, digest)
        it.executeQuery().use { result -> check(result.next()) }
    }
    return true
}
