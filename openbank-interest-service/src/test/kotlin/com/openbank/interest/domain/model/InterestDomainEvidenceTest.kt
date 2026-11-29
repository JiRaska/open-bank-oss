// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class InterestDomainEvidenceTest {

    private val stamp = OffsetDateTime.of(2026, 11, 29, 10, 0, 0, 0, ZoneOffset.UTC)

    @Test
    fun `accrual preserves product attribution and capitalization evidence`() {
        val accrual = InterestAccrual(
            accountId = UUID.fromString("00000000-0000-0000-0000-000000000011"),
            productId = "SAVINGS_CZK",
            configId = UUID.fromString("00000000-0000-0000-0000-000000000012"),
            accrualDate = LocalDate.of(2026, 11, 28),
            balance = BigDecimal("10000.00"),
            dailyRate = BigDecimal("0.0001164384"),
            accruedAmount = BigDecimal("1.16"),
            currency = "CZK",
            status = AccrualStatus.CAPITALIZED,
            capitalizedAt = stamp,
            createdAt = stamp.minusDays(1),
        )

        assertThat(accrual.productId).isEqualTo("SAVINGS_CZK")
        assertThat(accrual.capitalizedAt).isEqualTo(stamp)
        assertThat(accrual.copy(capitalizedAt = null).capitalizedAt).isNull()
    }

    @Test
    fun `summary preserves its currency and exact accrual count`() {
        val summary = AccrualSummary(
            accountId = UUID.fromString("00000000-0000-0000-0000-000000000021"),
            totalAccrued = BigDecimal("123.45"),
            currency = "CZK",
            fromDate = LocalDate.of(2026, 11, 1),
            toDate = LocalDate.of(2026, 11, 30),
            accrualCount = 30,
        )

        assertThat(summary.currency).isEqualTo("CZK")
        assertThat(summary.accrualCount).isEqualTo(30)
    }

    @Test
    fun `rate resolution failures retain their machine-actionable attribution`() {
        val accountId = UUID.fromString("00000000-0000-0000-0000-000000000031")
        val missing = RateConfigNotFoundException("SAVINGS_CZK", "CZK")
        val unresolved = CatalogRevisionUnresolvableException(accountId, "SAVINGS_CZK", "CZK")
        val unpinned = CatalogRevisionUnresolvableException(
            accountId = accountId,
            productId = "SAVINGS_CZK",
            currency = "CZK",
            unpinnedCatalogRate = true,
        )

        assertThat(missing.productId).isEqualTo("SAVINGS_CZK")
        assertThat(missing.currency).isEqualTo("CZK")
        assertThat(unresolved.productId).isEqualTo("SAVINGS_CZK")
        assertThat(unresolved.currency).isEqualTo("CZK")
        assertThat(unresolved.unpinnedCatalogRate).isFalse()
        assertThat(unpinned.unpinnedCatalogRate).isTrue()
    }
}
