// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.service

import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

class BorrowingBaseCalculatorTest {
    @Test
    fun `applies facility and debtor headroom across sellers`() {
        val availability = BorrowingBaseCalculator.availability(
            facilityLimit = Money.czk("100000"),
            facilityExposure = Money.czk("30000"),
            debtorLimit = Money.czk("60000"),
            debtorExposure = Money.czk("50000"),
            invoiceValue = Money.czk("20000"),
            terms = FundingTerms(BigDecimal("0.80"), BigDecimal("0.01")),
        )

        assertEquals(Money.czk("10000"), availability.debtorHeadroom)
        assertEquals(Money.czk("70000"), availability.facilityHeadroom)
        assertEquals(Money.czk("10000"), availability.availableAdvance)
    }

    @Test
    fun `an exhausted limit cannot become negative`() {
        assertThrows<IllegalArgumentException> {
            BorrowingBaseCalculator.availability(
                Money.czk("100"),
                Money.czk("101"),
                Money.czk("100"),
                Money.ZERO,
                Money.czk("1"),
                FundingTerms(BigDecimal("0.8"), BigDecimal.ZERO),
            )
        }
    }
}
