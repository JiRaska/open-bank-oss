// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.domain.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class IsinTest {

    @Test
    fun `accepts published ISINs`() {
        assertThat(Isin.isValid("US0378331005")).isTrue() // Apple
        assertThat(Isin.isValid("CZ0008019106")).isTrue() // ČEZ
        assertThat(Isin.isValid("AU0000XVGZA3")).isTrue() // national registry prefix
    }

    @Test
    fun `accepts ISIN-specific international prefixes`() {
        assertThat(Isin.isValid("XS0378331002")).isTrue() // XS prefix (Euroclear/Clearstream)
    }

    @Test
    fun `rejects a prefix that is not an ISO 3166 country code`() {
        assertThat(Isin.isValid("XX0378331005")).isFalse()
    }

    @Test
    fun `rejects a wrong Luhn check digit`() {
        assertThat(Isin.isValid("US0378331006")).isFalse()
    }

    @Test
    fun `rejects wrong length and non-uppercase wire format`() {
        assertThat(Isin.isValid("US037833100")).isFalse()
        assertThat(Isin.isValid("us0378331005")).isFalse()
    }
}
