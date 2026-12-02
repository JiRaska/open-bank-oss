// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class OfferingAxesTest {
    @Test
    fun `the vocabularies are exactly the ADR-0394 reference data`() {
        assertEquals(listOf("HOME", "FOS", "BRANCH"), OperatingModel.entries.map { it.name })
        assertEquals(
            listOf("DIRECT", "TIED_AGENT", "CREDIT_INTERMEDIARY", "EMBEDDED_PARTNER", "WHITE_LABEL"),
            DistributionArrangement.entries.map { it.name },
        )
        assertThrows(IllegalArgumentException::class.java) { OperatingModel.valueOf("SUBSIDIARY") }
        assertThrows(IllegalArgumentException::class.java) { DistributionArrangement.valueOf("UNKNOWN") }
    }

    @Test
    fun `every passport mode maps to a cross-border operating model and never to HOME`() {
        assertEquals(OperatingModel.FOS, PassportMode.FOS.operatingModel())
        assertEquals(OperatingModel.BRANCH, PassportMode.BRANCH.operatingModel())
        assertTrue(PassportMode.entries.none { it.operatingModel() == OperatingModel.HOME })
    }

    @Test
    fun `partner and programme ids are distinct types over the same uuid`() {
        val id = UUID.randomUUID()
        assertEquals(id, ProgrammeId(id).value)
        assertTrue(ProgrammeId(id) == ProgrammeId(id))
        assertFalse((PartnerId(id) as Any) == ProgrammeId(id))
    }

    @Test
    fun `a booking context without a programme is direct and one with a programme is not`() {
        val direct = BookingContext(UUID.randomUUID(), UUID.randomUUID(), "SK", "FOS")
        assertNull(direct.programmeId)
        val programme = ProgrammeId(UUID.randomUUID())
        val partnered = direct.copy(programmeId = programme)
        assertEquals(programme, partnered.programmeId)
        assertNotEquals(direct, partnered)
        assertThrows(IllegalArgumentException::class.java) { partnered.copy(mode = "HOME") }
    }
}
