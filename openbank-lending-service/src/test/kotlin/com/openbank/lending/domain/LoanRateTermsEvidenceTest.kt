// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain

import com.openbank.lending.domain.model.LoanRateIndex
import com.openbank.lending.domain.model.LoanRateTerms
import com.openbank.lending.domain.model.LoanRateType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class LoanRateTermsEvidenceTest {
    private val firstDue = LocalDate.parse("2027-01-15")

    @Test
    fun `floating terms retain index spread and reset schedule`() {
        val terms = LoanRateTerms(
            rateType = LoanRateType.FLOATING,
            rateIndex = LoanRateIndex.PRIBOR_3M,
            spread = BigDecimal("0.025"),
            resetFrequencyMonths = 3,
            nextResetDate = firstDue,
        )

        assertThatCode { terms.validate(firstDue) }.doesNotThrowAnyException()
        assertThat(terms.rateIndex).isEqualTo(LoanRateIndex.PRIBOR_3M)
        assertThat(terms.spread).isEqualByComparingTo("0.025")
        assertThat(terms.resetFrequencyMonths).isEqualTo(3)
        assertThat(terms.nextResetDate).isEqualTo(firstDue)
        assertThat(terms.jsonFields()).isEqualTo(
            "\"rateType\":\"FLOATING\",\"rateIndex\":\"PRIBOR_3M\",\"spread\":\"0.025\"," +
                "\"resetFrequencyMonths\":3,\"nextResetDate\":\"2027-01-15\",",
        )
        assertThat(LoanRateTerms.RESET_FREQUENCIES).containsExactlyInAnyOrder(1, 3, 6, 12)
    }

    @Test
    fun `floating terms reject unsupported frequency and a reset before first due date`() {
        val valid = LoanRateTerms(
            rateType = LoanRateType.FLOATING,
            rateIndex = LoanRateIndex.CZEONIA,
            spread = BigDecimal("0.02"),
            resetFrequencyMonths = 6,
            nextResetDate = firstDue,
        )

        assertThatThrownBy { valid.copy(resetFrequencyMonths = 2).validate(firstDue) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("resetFrequencyMonths")
        assertThatThrownBy { valid.copy(nextResetDate = firstDue.minusDays(1)).validate(firstDue) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("cannot precede")
        assertThatThrownBy { valid.copy(spread = null).validate(firstDue) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { LoanRateTerms.FIXED.copy(spread = BigDecimal.ZERO).validate(firstDue) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
