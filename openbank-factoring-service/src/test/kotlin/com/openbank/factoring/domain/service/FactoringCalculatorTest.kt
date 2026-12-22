// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.factoring.domain.service

import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

class FactoringCalculatorTest {
    private val terms = FundingTerms(BigDecimal("0.80"), BigDecimal("0.01"))

    @Test
    fun `calculates advance fee and final reserve release`() {
        val quote = FactoringCalculator.quote(Money.czk("100000"), terms)

        assertEquals(Money.czk("80000"), quote.advance)
        assertEquals(Money.czk("1000"), quote.fee)
        assertEquals(Money.czk("20000"), quote.reserve)
        assertEquals(Money.czk("19000"), quote.reserveRelease)
    }

    @Test
    fun `an amount with a third decimal is refused instead of rounded`() {
        assertThrows<IllegalArgumentException> { Money.czk("0.005") }
        assertEquals(Money.czk("1.50"), Money.czk("1.500"))
    }

    @Test
    fun `an amount the database cannot hold is refused before it is expanded`() {
        assertThrows<IllegalArgumentException> { Money.czk("1E+999999999") }
        assertThrows<IllegalArgumentException> { Money.czk("100000000000000000") }
        assertEquals("99999999999999999.99 CZK", Money.czk("99999999999999999.99").toString())
    }

    @Test
    fun `rounds once using currency minor units`() {
        val quote = FactoringCalculator.quote(Money.czk("100.05"), terms)

        assertEquals(Money.czk("80.04"), quote.advance)
        assertEquals(Money.czk("1.00"), quote.fee)
        assertEquals(Money.czk("20.01"), quote.reserve)
        assertEquals(Money.czk("19.01"), quote.reserveRelease)
    }

    @Test
    fun `rejects non CZK and invalid rates`() {
        assertThrows<IllegalArgumentException> { Money("10.00", "EUR") }
        assertThrows<IllegalArgumentException> { FundingTerms(BigDecimal("1.01"), BigDecimal.ZERO) }
        assertThrows<IllegalArgumentException> { FundingTerms(BigDecimal("0.8"), BigDecimal("-0.1")) }
        assertThrows<IllegalArgumentException> { FundingTerms(BigDecimal.ONE, BigDecimal("0.9")) }
    }

    @Test
    fun `credit note reduces remaining value and never below zero`() {
        assertEquals(
            Money.czk("75000"),
            FactoringCalculator.remainingAfterCredit(Money.czk("100000"), Money.ZERO, Money.czk("25000")),
        )
        assertThrows<IllegalArgumentException> {
            FactoringCalculator.remainingAfterCredit(Money.czk("100000"), Money.czk("90000"), Money.czk("20000"))
        }
    }
}
