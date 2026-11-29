// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.domain.shadow

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class ShadowLegacyDecisionEvidenceTest {

    @Test
    fun `legacy accrual carries its revision identity and pin decision in both directions`() {
        val accrual = ShadowLegacyAccrual(
            sourceId = UUID.fromString("00000000-0000-0000-0000-000000000011"),
            accountId = UUID.fromString("00000000-0000-0000-0000-000000000012"),
            productId = "SAVINGS_CZK",
            currency = "CZK",
            productRevisionId = "revision-2026-11",
            pinnedContentHash = "sha256:synthetic-revision-hash",
            accrualDate = LocalDate.of(2026, 11, 28),
            balance = BigDecimal("10000.00"),
            accruedAmount = BigDecimal("1.16"),
            decidedByPin = true,
        )
        val operatorOverride = accrual.copy(
            productRevisionId = null,
            pinnedContentHash = null,
            decidedByPin = false,
        )

        assertThat(accrual.productId).isEqualTo("SAVINGS_CZK")
        assertThat(accrual.currency).isEqualTo("CZK")
        assertThat(accrual.productRevisionId).isEqualTo("revision-2026-11")
        assertThat(accrual.pinnedContentHash).isEqualTo("sha256:synthetic-revision-hash")
        assertThat(accrual.decidedByPin).isTrue()
        assertThat(operatorOverride.productRevisionId).isNull()
        assertThat(operatorOverride.pinnedContentHash).isNull()
        assertThat(operatorOverride.decidedByPin).isFalse()
    }

    @Test
    fun `legacy capitalization carries the same catalog lineage as its source decision`() {
        val capitalization = ShadowLegacyCapitalization(
            sourceId = UUID.fromString("00000000-0000-0000-0000-000000000021"),
            accountId = UUID.fromString("00000000-0000-0000-0000-000000000022"),
            productId = "SAVINGS_CZK",
            currency = "CZK",
            productRevisionId = "revision-2026-11",
            pinnedContentHash = "sha256:synthetic-revision-hash",
            periodTo = LocalDate.of(2026, 11, 30),
            totalAccrued = BigDecimal("123.45"),
            grossAmount = BigDecimal("123.45"),
            taxAmount = BigDecimal("18.00"),
        )

        assertThat(capitalization.productId).isEqualTo("SAVINGS_CZK")
        assertThat(capitalization.currency).isEqualTo("CZK")
        assertThat(capitalization.productRevisionId).isEqualTo("revision-2026-11")
        assertThat(capitalization.pinnedContentHash).isEqualTo("sha256:synthetic-revision-hash")
    }
}
