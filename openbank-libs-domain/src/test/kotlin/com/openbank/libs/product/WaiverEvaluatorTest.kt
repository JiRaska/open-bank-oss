// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Unit coverage for the shared fee-waiver engine (ADR-0138 phase 1b): the parser recognises
 * the real, bilingual product conditions, and the evaluator fails closed on anything it
 * cannot actually evaluate.
 */
class WaiverEvaluatorTest {

    @Test
    fun `parses the personal current balance condition`() {
        val c = WaiveConditionParser.parse("Balance > 50 000 EUR") as WaivePredicate.Comparison
        assertThat(c.attribute).isEqualTo(WaiveAttribute.BALANCE)
        assertThat(c.operator).isEqualTo(WaiveOperator.GT)
        assertThat(c.threshold).isEqualByComparingTo("50000")
        assertThat(c.currency).isEqualTo("EUR")
    }

    @Test
    fun `parses the english turnover condition`() {
        val c = WaiveConditionParser.parse("Monthly turnover > 1 500 EUR") as WaivePredicate.Comparison
        assertThat(c.attribute).isEqualTo(WaiveAttribute.MONTHLY_TURNOVER)
        assertThat(c.threshold).isEqualByComparingTo("1500")
    }

    @Test
    fun `parses the czech turnover condition`() {
        val c = WaiveConditionParser.parse("Měsíční obrat > 25 000 CZK") as WaivePredicate.Comparison
        assertThat(c.attribute).isEqualTo(WaiveAttribute.MONTHLY_TURNOVER)
        assertThat(c.threshold).isEqualByComparingTo("25000")
        assertThat(c.currency).isEqualTo("CZK")
    }

    @Test
    fun `parses the czech aggregate pocket balance condition`() {
        val c = WaiveConditionParser.parse("Souhrnný zůstatek kapes > 20 000 EUR") as WaivePredicate.Comparison
        assertThat(c.attribute).isEqualTo(WaiveAttribute.AGGREGATE_POCKET_BALANCE)
        assertThat(c.threshold).isEqualByComparingTo("20000")
    }

    @Test
    fun `unknown attribute is unparseable`() {
        assertThat(WaiveConditionParser.parse("Karma > 9000"))
            .isInstanceOf(WaivePredicate.Unparseable::class.java)
    }

    @Test
    fun `free text without an operator is unparseable`() {
        assertThat(WaiveConditionParser.parse("waived for loyal customers"))
            .isInstanceOf(WaivePredicate.Unparseable::class.java)
    }

    @Test
    fun `waives when balance is over the threshold`() {
        val r = WaiverEvaluator.evaluate(
            "Balance > 50 000 EUR",
            FeeContext(balance = BigDecimal("60000"), currency = "EUR"),
        )
        assertThat(r).isEqualTo(WaiveReason.WAIVED_BY_CONDITION)
        assertThat(
            WaiverEvaluator.isWaived(
                "Balance > 50 000 EUR",
                FeeContext(balance = BigDecimal("60000"), currency = "EUR"),
            ),
        )
            .isTrue()
    }

    @Test
    fun `does not waive when balance is under the threshold`() {
        val r = WaiverEvaluator.evaluate(
            "Balance > 50 000 EUR",
            FeeContext(balance = BigDecimal("40000"), currency = "EUR"),
        )
        assertThat(r).isEqualTo(WaiveReason.CONDITION_NOT_MET)
    }

    @Test
    fun `fails closed on an unparseable condition`() {
        val r = WaiverEvaluator.evaluate(
            "waived for loyal customers",
            FeeContext(balance = BigDecimal("100000"), currency = "EUR"),
        )
        assertThat(r).isEqualTo(WaiveReason.CONDITION_NOT_EVALUABLE)
    }

    @Test
    fun `fails closed when the context attribute is missing`() {
        val r = WaiverEvaluator.evaluate("Balance > 50 000 EUR", FeeContext(currency = "EUR"))
        assertThat(r).isEqualTo(WaiveReason.CONTEXT_UNKNOWN)
    }

    @Test
    fun `fails closed on a currency mismatch`() {
        val r = WaiverEvaluator.evaluate(
            "Balance > 50 000 EUR",
            FeeContext(balance = BigDecimal("60000"), currency = "CZK"),
        )
        assertThat(r).isEqualTo(WaiveReason.CURRENCY_MISMATCH)
    }

    @Test
    fun `a blank condition is NO_CONDITION`() {
        assertThat(WaiverEvaluator.evaluate(null, FeeContext())).isEqualTo(WaiveReason.NO_CONDITION)
        assertThat(WaiverEvaluator.evaluate("  ", FeeContext())).isEqualTo(WaiveReason.NO_CONDITION)
    }

    @Test
    fun `waives by segment equality`() {
        val r = WaiverEvaluator.evaluate("segment == PREMIUM", FeeContext(segment = "premium"))
        assertThat(r).isEqualTo(WaiveReason.WAIVED_BY_CONDITION)
    }

    @Test
    fun `evaluates the czech turnover waiver end to end`() {
        val r = WaiverEvaluator.evaluate(
            "Měsíční obrat > 25 000 CZK",
            FeeContext(monthlyTurnover = BigDecimal("30000"), currency = "CZK"),
        )
        assertThat(r).isEqualTo(WaiveReason.WAIVED_BY_CONDITION)
    }

    @Test
    fun `a comma that is not a thousands grouping is unparseable`() {
        listOf("2,5", "0,500", "01,000", "1,00", "1 000,5", "1 500,000", "1,000,00", ",500").forEach {
            assertThat(WaiveConditionParser.parse("Balance > $it EUR"))
                .describedAs(it)
                .isInstanceOf(WaivePredicate.Unparseable::class.java)
        }
    }

    @Test
    fun `a well formed thousands grouping still parses`() {
        mapOf("1,500" to "1500", "50,000.50" to "50000.50", "1,000,000" to "1000000").forEach { (authored, value) ->
            val c = WaiveConditionParser.parse("Balance > $authored EUR") as WaivePredicate.Comparison
            assertThat(c.threshold).describedAs(authored).isEqualByComparingTo(value)
        }
    }

    @Test
    fun `an exponent or an absurd magnitude is unparseable`() {
        val padded = "0".repeat(100) + "5"
        listOf("1e40", "1E3", "5e-40", ".5", "5.", "1234567890123456789", "1,234,567,890,123,456,789", padded).forEach {
            assertThat(WaiveConditionParser.parse("Balance > $it EUR"))
                .describedAs(it)
                .isInstanceOf(WaivePredicate.Unparseable::class.java)
        }
    }

    @Test
    fun `trailing clauses or a comma after a text operator are unparseable`() {
        listOf(
            "segment == PREMIUM and balance",
            "segment != RETAIL or SME",
            "segment != RETAIL,SME",
            "currency == EUR only",
        ).forEach {
            assertThat(WaiveConditionParser.parse(it))
                .describedAs(it)
                .isInstanceOf(WaivePredicate.Unparseable::class.java)
        }
    }
}
