// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.domain.error

import com.openbank.libs.domain.error.ErrorCategory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DomesticSchemeErrorEvidenceTest {
    @Test
    fun `scheme error exposes stable client and retry semantics`() {
        val error = DomesticSchemeErrorCode.CURRENCY_NOT_ALLOWED

        assertThat(error.code).isEqualTo("CURRENCY_NOT_ALLOWED")
        assertThat(error.title).isEqualTo("The currency is not allowed by the payment scheme")
        assertThat(error.category).isEqualTo(ErrorCategory.VALIDATION)
        assertThat(error.retryable).isFalse()
    }
}
