// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerPaymentView
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class SwiftPaymentAmountTest {
    private val mapper = ObjectMapper()

    @ParameterizedTest
    @CsvSource("EUR, 0, 0.00", "JPY, 1, 1", "KWD, 1, 0.001")
    fun `a SWIFT amount preserves trailing zeros and minor units`(code: String, minor: Long, expected: String) {
        val message = mapper.createObjectNode().put("currency", code).put("amountMinorUnits", minor)
        val shown = CustomerPaymentView.swiftStatus(mapper, message)
        assertThat(shown.path("amount").textValue()).isEqualTo(expected)
    }

    @ParameterizedTest
    @ValueSource(strings = ["ZZZ", "eur", "XAU", "DEM", "HRK"])
    fun `an unknown, noncanonical or withdrawn code keeps the original currency without an amount`(code: String) {
        val message = mapper.createObjectNode()
            .put("status", "COMPLETED")
            .put("currency", code)
            .put("amountMinorUnits", 12050L)
        val shown = CustomerPaymentView.swiftStatus(mapper, message)
        assertThat(shown.path("status").textValue()).isEqualTo("COMPLETED")
        assertThat(shown.path("currency").textValue()).isEqualTo(code)
        assertThat(shown.has("amount")).isFalse()
        assertThat(shown.has("amountMinorUnits")).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["currency", "amountMinorUnits"])
    fun `a missing input never becomes a zero SWIFT amount`(missing: String) {
        val message = mapper.createObjectNode().put("currency", "EUR").put("amountMinorUnits", 12050L)
        message.remove(missing)
        val shown = CustomerPaymentView.swiftStatus(mapper, message)
        assertThat(shown.has("amount")).isFalse()
    }
}
