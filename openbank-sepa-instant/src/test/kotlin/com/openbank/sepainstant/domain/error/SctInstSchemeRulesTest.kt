// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.domain.error

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ValidationFailure
import com.openbank.libs.domain.error.Violation
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class SctInstSchemeRulesTest {

    @Test
    fun `EUR satisfies the scheme currency rule`() {
        assertThatCode { SctInstSchemeRules.requireSchemeCurrency(Money.of("123.45", "EUR")) }
            .doesNotThrowAnyException()
    }

    @Test
    fun `another valid ISO currency is refused with the stable scheme error contract`() {
        assertThatThrownBy { SctInstSchemeRules.requireSchemeCurrency(Money.of("123.45", "USD")) }
            .isInstanceOfSatisfying(ValidationFailure::class.java) { failure ->
                assertThat(failure.clientMessage).isEqualTo("currency: SCT Inst accepts EUR only")
                assertThat(failure.violations).containsExactly(
                    Violation("currency", "SCT Inst accepts EUR only", "CURRENCY_NOT_ALLOWED"),
                )
                assertThat(failure.errorCode).isEqualTo(SctInstErrorCode.CURRENCY_NOT_ALLOWED)
                assertThat(failure.message).contains("USD")
            }

        val code = SctInstErrorCode.CURRENCY_NOT_ALLOWED
        assertThat(code.code).isEqualTo("CURRENCY_NOT_ALLOWED")
        assertThat(code.title).isEqualTo("The currency is not allowed by the payment scheme")
        assertThat(code.category).isEqualTo(ErrorCategory.VALIDATION)
        assertThat(code.retryable).isFalse()
    }
}
