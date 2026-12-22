// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.domain.passport

import com.openbank.libs.market.CountryPackConformanceFixtures
import com.openbank.productcatalog.CountryPackFixtureScope
import com.openbank.productcatalog.CountryPackTestSigning
import com.openbank.productcatalog.canonicalCountryPack
import com.openbank.productcatalog.infrastructure.signing.JcaCountryPackSignatureVerifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class StoredCountryPackAdmissionTest {
    @Test
    fun `timestamptz rounding matches PostgreSQL half-to-even microseconds`() {
        assertEquals(
            Instant.parse("2026-06-01T12:00:00.123457Z"),
            persistedCountryPackInstant(Instant.parse("2026-06-01T12:00:00.123456789Z")),
        )
        assertEquals(
            Instant.parse("2026-06-01T12:00:00.123456Z"),
            persistedCountryPackInstant(Instant.parse("2026-06-01T12:00:00.123456500Z")),
        )
        assertEquals(
            Instant.parse("2026-06-01T12:00:00.123456Z"),
            persistedCountryPackInstant(Instant.parse("2026-06-01T12:00:00.123456499Z")),
        )
        assertEquals(
            Instant.parse("2026-06-01T12:00:00.123457Z"),
            persistedCountryPackInstant(Instant.parse("2026-06-01T12:00:00.123456501Z")),
        )
        assertEquals(
            Instant.parse("2026-06-01T12:00:00.123458Z"),
            persistedCountryPackInstant(Instant.parse("2026-06-01T12:00:00.123457500Z")),
        )
        assertEquals(
            Instant.parse("2026-06-01T12:00:01Z"),
            persistedCountryPackInstant(Instant.parse("2026-06-01T12:00:00.999999500Z")),
        )
        assertEquals(
            Instant.parse("1969-12-31T23:59:59.123457Z"),
            persistedCountryPackInstant(Instant.parse("1969-12-31T23:59:59.123456789Z")),
        )
    }

    @Test
    fun `admission accepts a signed snapshot whose nanoseconds PostgreSQL rounded away`() {
        val from = Instant.parse("2026-06-01T12:00:00.123456789Z")
        val until = Instant.parse("2026-06-02T12:00:00.123457500Z")
        val fixture = canonicalCountryPack(
            CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = UUID.randomUUID()),
            effectiveFrom = from,
            effectiveUntil = until,
        )
        val record = stored(fixture, persistedCountryPackInstant(from), persistedCountryPackInstant(until))
        assertTrue(admission(record).verify(record, record.market, record.digest, record.effectiveFrom))
    }

    @Test
    fun `admission refuses a persisted window that is not the rounded signed instant`() {
        val from = Instant.parse("2026-06-01T12:00:00.123456789Z")
        val fixture = canonicalCountryPack(
            CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = UUID.randomUUID()),
            effectiveFrom = from,
        )
        val shifted = persistedCountryPackInstant(from).plusNanos(1_000)
        val record = stored(fixture, shifted, null)
        assertFalse(admission(record).verify(record, record.market, record.digest, shifted))
    }

    private fun admission(record: StoredCountryPack): StoredCountryPackAdmission {
        val verifier = JcaCountryPackSignatureVerifier(
            mapOf(CountryPackTestSigning.KEY_ID to CountryPackTestSigning.keys.public),
        )
        val known = CountryPackConformanceFixtures.manifest(record.market).packs.single()
        return StoredCountryPackAdmission(
            CountryPackAdmission(verifier, CountryPackRegistry { reference -> reference == known }),
        )
    }

    private fun stored(
        fixture: com.openbank.productcatalog.CanonicalCountryPackFixture,
        effectiveFrom: Instant,
        effectiveUntil: Instant?,
    ): StoredCountryPack {
        val signature = requireNotNull(fixture.manifest.signature)
        return StoredCountryPack(
            market = fixture.manifest.market,
            digest = fixture.digest,
            snapshot = fixture.snapshot,
            proposedBy = UUID.randomUUID(),
            approvedBy = UUID.randomUUID(),
            approvedSnapshotHash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(fixture.snapshot.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) },
            effectiveFrom = effectiveFrom,
            effectiveUntil = effectiveUntil,
            signatureKeyId = signature.keyId,
            signatureAlgorithm = signature.algorithm,
            signatureValue = signature.value,
            signingInputProfile = signature.signingInputProfile,
            packReferencesVerified = true,
        )
    }
}
