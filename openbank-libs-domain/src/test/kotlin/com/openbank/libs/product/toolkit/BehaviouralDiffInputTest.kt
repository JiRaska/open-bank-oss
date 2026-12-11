// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.product.ir.IrFixtures
import com.openbank.libs.product.replay.DiffOptions
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class BehaviouralDiffInputTest {

    private val good = """
        {"range": {"from": "2026-01-01", "to": "2026-03-31", "zone": "UTC"},
         "materialityThreshold": "2.50", "seed": 7,
         "accounts": [{"id": "a", "initialState": {"currency": "EUR", "balance": "500.00", "openedOn": "2026-01-01"},
                       "postings": [{"on": "2026-01-15", "kind": "DEPOSIT", "direction": "CREDIT", "amount": "100.00"}]}]}
    """.trimIndent()

    @Test
    fun `a well-formed document maps onto the replay model`() {
        val parsed = BehaviouralDiffInput.parse(good)
        assertThat(parsed.range.from).isEqualTo(LocalDate.of(2026, 1, 1))
        assertThat(parsed.range.days).isEqualTo(90)
        assertThat(parsed.options).isEqualTo(DiffOptions(BigDecimal("2.50")))
        assertThat(parsed.portfolio.seed).isEqualTo(7L)
        assertThat(parsed.portfolio.accounts.single().postings.single().posting.amount).isEqualByComparingTo("100")
    }

    @Test
    fun `defaults apply only to the optional members`() {
        val parsed = BehaviouralDiffInput.parse(good.replace("\"materialityThreshold\": \"2.50\", \"seed\": 7,", ""))
        assertThat(parsed.options).isEqualTo(DiffOptions())
        assertThat(parsed.portfolio.seed).isNull()
    }

    @Test
    fun `every malformed field is an input error naming its path, never a partial parse`() {
        val cases = mapOf(
            "not json" to "portfolio is not valid JSON",
            "[]" to "portfolio must be a JSON object",
            good.replace("\"range\"", "\"rnage\"") to "portfolio: unknown member(s) [rnage]",
            good.replace("\"2026-03-31\"", "\"March\"") to "portfolio.range.to",
            good.replace("\"2026-03-31\"", "\"2025-12-31\"") to "portfolio.range:",
            good.replace("\"UTC\"", "\"Mars/Base\"") to "portfolio.range.zone",
            good.replace("\"2.50\"", "\"-1\"") to "portfolio.materialityThreshold",
            good.replace("\"seed\": 7", "\"seed\": 7.5") to "portfolio.seed",
            good.replace("\"id\": \"a\"", "\"id\": \"\"") to "portfolio.accounts[0].id",
            good.replace("\"currency\": \"EUR\", ", "") to "portfolio.accounts[0].initialState",
            good.replace("\"DEPOSIT\"", "\"GIFT\"") to "portfolio.accounts[0].postings[0].kind",
            good.replace("\"CREDIT\"", "\"UP\"") to "portfolio.accounts[0].postings[0].direction",
            good.replace("\"100.00\"", "\"lots\"") to "portfolio.accounts[0].postings[0].amount",
            good.replace("\"amount\": \"100.00\"", "\"amount\": \"100.00\", \"memo\": \"x\"") to
                "portfolio.accounts[0].postings[0]: unknown member(s) [memo]",
            good.replace(
                "\"accounts\": [",
                "\"accounts\": [{\"id\": \"a\", \"initialState\": " +
                    "{\"currency\": \"EUR\", \"balance\": \"1\", \"openedOn\": \"2026-01-01\"}, \"postings\": []}, ",
            ) to
                "portfolio.accounts: account ids must be unique",
        )
        cases.forEach { (doc, message) ->
            assertThatThrownBy { BehaviouralDiffInput.parse(doc) }
                .describedAs(message)
                .isInstanceOf(ProductInputException::class.java)
                .hasMessageContaining(message)
        }
    }

    @Test
    fun `the diff is the canonical ProductBehaviourDiff and identical revisions are identical`() {
        val rev = IrFixtures.savings()
        val diff = BehaviouralDiffInput.diff(rev, rev, good, IrFixtures.StubArithmetic)
        assertThat(diff.valid).isTrue()
        assertThat(diff.identical).isTrue()
        assertThat(diff.canonicalJson).startsWith("{").contains("\"schema\":\"openbank.product-behaviour-diff.v1\"")
    }
}
