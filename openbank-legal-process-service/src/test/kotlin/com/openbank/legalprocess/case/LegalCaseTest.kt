// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.util.UUID

class LegalCaseTest {
    @ParameterizedTest
    @EnumSource(LegalInstrumentKind::class)
    internal fun `all three supported instrument kinds produce review-only revisions`(kind: LegalInstrumentKind) {
        val snapshot = snapshot(
            kind = kind,
            servedAt = if (kind == LegalInstrumentKind.INSOLVENCY) null else SERVED,
            publishedAt = if (kind == LegalInstrumentKind.INSOLVENCY) SERVED else null,
        )

        assertEquals(kind, snapshot.validated().kind)
        assertEquals(VerificationStatus.REVIEW_REQUIRED, snapshot.verificationStatus)
    }

    @ParameterizedTest
    @ValueSource(strings = ["ESTATE", "CRIMINAL_SEIZURE", "UNKNOWN", ""])
    fun `deferred and unknown instrument kinds are rejected`(kind: String) {
        assertThrows<IllegalArgumentException> { LegalInstrumentKind.parse(kind) }
    }

    @Test
    fun `served and published timestamps are kind specific and never conflated`() {
        assertThrows<IllegalArgumentException> { snapshot(servedAt = null).validated() }
        assertThrows<IllegalArgumentException> {
            snapshot(kind = LegalInstrumentKind.INSOLVENCY, servedAt = SERVED, publishedAt = null).validated()
        }
        assertThrows<IllegalArgumentException> { snapshot(publishedAt = SERVED).validated() }

        val valid = snapshot().validated()
        assertEquals(ISSUED, valid.issuedAt)
        assertEquals(SERVED, valid.servedAt)
        assertEquals(TRIGGER, valid.triggerAt)
        assertEquals(KNOWN, valid.knownAt)
        assertFalse(valid.digest().contains("appliedAt", ignoreCase = true))
    }

    @Test
    fun `timestamp evidence digest and review-data invariants fail closed`() {
        assertThrows<IllegalArgumentException> { snapshot(knownAt = TRIGGER.minusSeconds(1)).validated() }
        assertThrows<IllegalArgumentException> { snapshot(evidenceReference = " ").validated() }
        assertThrows<IllegalArgumentException> { snapshot(evidenceDigest = "not-a-digest").validated() }
        assertThrows<IllegalArgumentException> { snapshot(packRevision = "").validated() }
        assertThrows<IllegalArgumentException> { snapshot(reviewData = emptyMap()).validated() }
    }

    @Test
    fun `digest covers the complete snapshot using an unambiguous canonical form`() {
        val original = snapshot()
        assertEquals(original.digest(), original.copy().digest())
        assertNotEquals(original.digest(), original.copy(authorityReference = "other").digest())
        assertNotEquals(
            original.digest(),
            original.copy(reviewData = mapOf("authorityReference" to "OTHER-1")).digest(),
        )
        assertNotEquals(original.digest(), original.copy(servedAt = SERVED.plusSeconds(1)).digest())
    }

    @Test
    fun `metrics expose only bounded operation counters and conflicts`() {
        val registry = SimpleMeterRegistry()
        val metrics = LegalCaseMetrics(registry)
        metrics.operation(LegalCaseOperation.CREATE)
        metrics.conflict(LegalCaseOperation.ASSIGN)

        val meters = registry.meters
        assertEquals(2, meters.size)
        assertTrue(meters.all { meter -> meter.id.tags.all { it.key == "operation" } })
        assertTrue(meters.none { meter -> meter.id.tags.any { it.key.contains("case") || it.key.contains("party") } })
    }

    private fun snapshot(
        kind: LegalInstrumentKind = LegalInstrumentKind.ENFORCEMENT,
        servedAt: Instant? = SERVED,
        publishedAt: Instant? = null,
        knownAt: Instant = KNOWN,
        evidenceReference: String = "evidence/notice-1.zfo",
        evidenceDigest: String = "a".repeat(64),
        packRevision: String = "cz-2026.1",
        authorityReference: String = "EX-2026-1",
        reviewData: Map<String, String> = mapOf("authorityReference" to authorityReference),
    ) = LegalInstrumentSnapshot(
        kind = kind,
        jurisdiction = "CZ",
        subjectPartyId = UUID.randomUUID(),
        issuedAt = ISSUED,
        servedAt = servedAt,
        publishedAt = publishedAt,
        triggerAt = TRIGGER,
        knownAt = knownAt,
        authorityReference = authorityReference,
        evidenceReference = evidenceReference,
        evidenceDigest = evidenceDigest,
        packRevision = packRevision,
        reviewData = reviewData,
    )

    private companion object {
        val ISSUED: Instant = Instant.parse("2026-12-01T08:00:00Z")
        val SERVED: Instant = Instant.parse("2026-12-02T09:00:00Z")
        val TRIGGER: Instant = Instant.parse("2026-12-02T09:00:00Z")
        val KNOWN: Instant = Instant.parse("2026-12-03T10:00:00Z")
    }
}
