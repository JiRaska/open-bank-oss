// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.ir

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class ProductIrNumberBoundsTest {

    private fun problems(parse: () -> Unit): List<String> {
        val e = catchThrowable { parse() }
        assertThat(e).isInstanceOf(ProductIrValidationException::class.java)
        return (e as ProductIrValidationException).problems.map { "${it.path}: ${it.message}" }
    }

    private fun savingsWithRate(literal: String) =
        IrFixtures.savingsJson.replace("\"rate\": \"0.0250\"", "\"rate\": $literal")

    @Test
    fun `a decimal outside the bounds is a parse problem, as a number or a string`() {
        // A JSON number is refused by the reader, a decimal string by the parser at its path.
        listOf("1e1000", "0e1000", "0e-1000").forEach {
            assertThat(problems { ProductIrParser.parse(savingsWithRate(it)) })
                .describedAs(it)
                .anyMatch { p -> p.startsWith("/: number out of range") }
        }
        listOf("\"1234567890123456789\"", "\"0.${"0".repeat(40)}\"").forEach {
            assertThat(problems { ProductIrParser.parse(savingsWithRate(it)) })
                .describedAs(it)
                .anyMatch { p -> p.startsWith("/interest/rate: number out of range") }
        }
    }

    @Test
    fun `an over long decimal string is a parse problem at its path`() {
        assertThat(problems { ProductIrParser.parse(savingsWithRate("\"${"0".repeat(100)}1\"")) })
            .anyMatch { it.startsWith("/interest/rate: number out of range") }
    }

    @Test
    fun `an integer outside the bounds is a parse problem`() {
        val json = IrFixtures.savingsJson.replace("\"days\": 30", "\"days\": 1e1000")
        assertThat(problems { ProductIrParser.parse(json) }).anyMatch { it.startsWith("/: number out of range") }
    }

    @Test
    fun `the tree entry path holds the same bound`() {
        @Suppress("UNCHECKED_CAST")
        val tree = IrJson.parse(IrFixtures.savingsJson) as Map<String, Any?>
        assertThat(problems { ProductIrParser.fromTree(tree + ("irVersion" to BigDecimal("1e1000"))) })
            .anyMatch { it.startsWith("/irVersion: number out of range") }
    }

    @Test
    fun `an exponent BigDecimal cannot hold is a parse problem`() {
        assertThat(problems { ProductIrParser.parse(savingsWithRate("1e99999999999")) })
            .anyMatch { it.contains("number out of range") }
    }

    @Test
    fun `exponent notation and padded decimals within the bounds stay legal and hash alike`() {
        val json = IrFixtures.savingsJson
        val plain = ProductIrParser.parse(json)
        val authored = json
            .replace("\"50000.00\"", "5e4")
            .replace("\"rate\": \"0.0250\"", "\"rate\": \"0.02500000000000\"")
        assertThat(authored).isNotEqualTo(json)
        assertThat(ProductIrParser.parse(authored).revisionHash).isEqualTo(plain.revisionHash)
    }
}
