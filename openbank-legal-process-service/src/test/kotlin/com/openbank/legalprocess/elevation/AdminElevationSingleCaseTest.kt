// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class AdminElevationSingleCaseTest {
    private val caseId = UUID.randomUUID()
    private val otherCase = UUID.randomUUID()
    private val now = Instant.parse("2026-12-28T12:00:00Z")

    private fun request(restricted: Boolean, id: UUID?) = ElevationRequest.validate(
        "Review a restricted legal case",
        "OB-77",
        listOf("ROLE_LEGAL_OFFICER"),
        "READ",
        restricted,
        id,
    )

    private fun active() = AdminElevation(
        id = UUID.randomUUID(),
        subject = "maker",
        roles = listOf("ROLE_LEGAL_OFFICER"),
        access = ElevationAccess.READ,
        reason = "Review a restricted legal case",
        ticketRef = "OB-77",
        status = ElevationStatus.ACTIVE,
        requestedAt = now,
        approvedBy = "checker",
        grantedAt = now,
        expiresAt = now.plusSeconds(60),
        restricted = true,
        restrictedCaseId = caseId,
    )

    @Test
    fun `a restricted request requires one case and ordinary requests cannot name one`() {
        assertTrue(request(true, caseId).caseId == caseId)
        assertFalse(request(false, null).restricted)
        assertThrows(IllegalArgumentException::class.java) { request(true, null) }
        assertThrows(IllegalArgumentException::class.java) { request(false, caseId) }
    }

    @Test
    fun `the checker must acknowledge the exact stored case`() {
        val record = active()
        assertTrue(record.acknowledgesScope(true, caseId))
        assertFalse(record.acknowledgesScope(true, otherCase))
        assertFalse(record.acknowledgesScope(true, null))
        assertFalse(record.acknowledgesScope(false, caseId))
        assertFalse(record.copy(restrictedCaseId = null).acknowledgesScope(true, null))
        assertTrue(record.copy(restricted = false, restrictedCaseId = null).acknowledgesScope(false, null))
    }

    @Test
    fun `legacy global and unapproved grants cannot be used even before expiry`() {
        val record = active()
        assertTrue(record.restrictedGranted())
        assertTrue(record.liveAt(now))
        assertFalse(record.liveAt(now.plusSeconds(60)))
        for (invalid in listOf(
            record.copy(restrictedCaseId = null),
            record.copy(approvedBy = null),
            record.copy(approvedBy = record.subject),
        )) {
            assertFalse(invalid.restrictedGranted())
            assertFalse(invalid.liveAt(now))
        }
    }
}
