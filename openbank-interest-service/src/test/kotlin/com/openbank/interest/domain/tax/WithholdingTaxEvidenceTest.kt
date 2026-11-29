// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.domain.tax

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class WithholdingTaxEvidenceTest {

    @Test
    fun `withholding preserves taxpayer exemption and remittance lineage`() {
        val remittanceId = UUID.fromString("00000000-0000-0000-0000-000000000013")
        val withholding = WithholdingTax(
            capitalizationId = UUID.fromString("00000000-0000-0000-0000-000000000011"),
            accountId = UUID.fromString("00000000-0000-0000-0000-000000000012"),
            partyRef = "synthetic-party-reference",
            periodFrom = LocalDate.of(2026, 11, 1),
            periodTo = LocalDate.of(2026, 11, 30),
            taxableBase = BigDecimal("123"),
            rate = BigDecimal("0.15"),
            taxAmount = BigDecimal("18"),
            currency = "CZK",
            treatment = WithholdingTreatment.EXEMPT,
            exemptCode = "CZ-TREATY",
            status = WithholdingTaxStatus.REMITTED,
            remittanceId = remittanceId,
            createdAt = OffsetDateTime.of(2026, 11, 29, 10, 0, 0, 0, ZoneOffset.UTC),
        )

        assertThat(withholding.partyRef).isEqualTo("synthetic-party-reference")
        assertThat(withholding.exemptCode).isEqualTo("CZ-TREATY")
        assertThat(withholding.remittanceId).isEqualTo(remittanceId)
    }
}
