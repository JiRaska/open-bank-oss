// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

class PassportGrantProposalTest {
    private val from = OffsetDateTime.parse("2027-01-01T00:00:00Z")
    private val proposal = PassportGrantProposal(
        bankId = UUID.randomUUID(),
        establishmentId = UUID.randomUUID(),
        hostCountry = "SK",
        mode = "FOS",
        offeringId = UUID.randomUUID(),
        channel = "WEB",
        customerSegment = "RETAIL",
        packSetDigest = "a".repeat(64),
        evidenceRef = "synthetic-proof",
        effectiveFrom = from,
        effectiveUntil = from.plusDays(1),
    )

    @Test
    fun `the home country comes from the deployment, not from a literal`() {
        proposal.validate("CZ")
        proposal.copy(hostCountry = "CZ").validate("SK")
        assertThrows(IllegalArgumentException::class.java) { proposal.validate("SK") }
        assertThrows(IllegalArgumentException::class.java) { proposal.copy(hostCountry = "CZ").validate("CZ") }
        assertThrows(IllegalArgumentException::class.java) { proposal.copy(mode = "HOME").validate("CZ") }
    }
}
