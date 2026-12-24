// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.rest.dto

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * The MT103 requests customer-edge sends, parsed as this service parses them. customer-edge's
 * `SwiftCurrencyScaleTest` asserts that it produces exactly these requests, so both sides agree on
 * the number of decimals of each currency.
 */
class CustomerEdgeExampleTest {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    @Test
    fun `an amount from customer-edge is read as the amount the customer entered`() {
        val examples =
            mapper.readTree(checkNotNull(javaClass.getResource("/contract-examples/customer-edge-mt103.json")))
        assertThat(examples.map { it.path("request").path("currency").asText() }).contains("EUR", "JPY", "KWD")
        examples.forEach { example ->
            val command = mapper.treeToValue(example.path("request"), SendSwiftRequest::class.java).toCommand()
            val currency = example.path("request").path("currency").asText()
            assertThat(command.amount)
                .isEqualTo(Money.of(BigDecimal(example.path("majorUnits").asText()), currency))
            assertThat(command.amount.amount).isEqualByComparingTo(example.path("customerAmount").asText())
        }
    }
}
