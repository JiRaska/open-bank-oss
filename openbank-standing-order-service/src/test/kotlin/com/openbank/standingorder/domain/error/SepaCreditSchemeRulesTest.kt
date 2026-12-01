// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.standingorder.domain.error

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ValidationFailure
import com.openbank.libs.domain.error.Violation
import com.openbank.standingorder.domain.model.PaymentType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class SepaCreditSchemeRulesTest {

    @Test
    fun `EUR satisfies the SEPA credit currency rule in either case`() {
        assertThatCode {
            SepaCreditSchemeRules.requireRailCurrency(PaymentType.SEPA_CREDIT, "EUR")
            SepaCreditSchemeRules.requireRailCurrency(PaymentType.SEPA_CREDIT, "eur")
        }.doesNotThrowAnyException()
    }

    @Test
    fun `non-EUR SEPA credit is refused with the stable scheme error contract`() {
        assertThatThrownBy {
            SepaCreditSchemeRules.requireRailCurrency(PaymentType.SEPA_CREDIT, "USD")
        }.isInstanceOfSatisfying(ValidationFailure::class.java) { failure ->
            assertThat(failure.clientMessage).isEqualTo("currency: SEPA_CREDIT accepts EUR only")
            assertThat(failure.violations).containsExactly(
                Violation("currency", "SEPA_CREDIT accepts EUR only", "CURRENCY_NOT_ALLOWED"),
            )
            assertThat(failure.errorCode).isEqualTo(StandingOrderErrorCode.CURRENCY_NOT_ALLOWED)
            assertThat(failure.clientMessage).doesNotContain("USD")
        }

        val code = StandingOrderErrorCode.CURRENCY_NOT_ALLOWED
        assertThat(code.code).isEqualTo("CURRENCY_NOT_ALLOWED")
        assertThat(code.title).isEqualTo("The currency is not allowed by the payment scheme")
        assertThat(code.category).isEqualTo(ErrorCategory.VALIDATION)
        assertThat(code.retryable).isFalse()
    }
}
