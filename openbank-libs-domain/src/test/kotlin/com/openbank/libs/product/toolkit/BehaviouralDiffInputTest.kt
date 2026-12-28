// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.product.ir.IrFixtures
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.replay.DiffOptions
import com.openbank.libs.product.replay.ProductBehaviourDiff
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
    fun `the initial state carries the maturity of a rolled-over deposit, and rejects a wrong type`() {
        val opened = "\"openedOn\": \"2026-01-01\""
        val parsed = BehaviouralDiffInput.parse(good.replace(opened, "$opened, \"maturesOn\": \"2027-01-01\""))
        assertThat(parsed.portfolio.accounts.single().initialState.maturesOn).isEqualTo(LocalDate.of(2027, 1, 1))
        listOf("20270101", "\"2027-13-01\"").forEach { bad ->
            assertThatThrownBy { BehaviouralDiffInput.parse(good.replace(opened, "$opened, \"maturesOn\": $bad")) }
                .isInstanceOf(ProductInputException::class.java)
                .hasMessageContaining("portfolio.accounts[0].initialState.maturesOn")
        }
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
            good.replace("\"currency\": \"EUR\", ", "") to "portfolio.accounts[0].initialState.currency",
            good.replace(
                "\"currency\": \"EUR\"",
                "\"currency\": \"\"",
            ) to "portfolio.accounts[0].initialState.currency",
            good.replace("\"balance\": \"500.00\"", "\"balanc\": \"500.00\"") to
                "portfolio.accounts[0].initialState: unknown member(s) [balanc]",
            good.replace("\"balance\": \"500.00\", ", "") to "portfolio.accounts[0].initialState.balance is required",
            good.replace(
                "\"openedOn\": \"2026-01-01\"}",
                "\"openedOn\": \"2026-01-01\", \"events\": [{\"knd\": 1}]}",
            ) to
                "portfolio.accounts[0].initialState.events[0]: unknown member(s) [knd]",
            good.replace("\"on\": \"2026-01-15\"", "\"on\": \"2026-04-01\"") to
                "portfolio.accounts[0].postings[0].on: 2026-04-01 is outside the range 2026-01-01..2026-03-31",
            good.replace("\"on\": \"2026-01-15\"", "\"on\": \"2025-12-31\"") to "is outside the range",
            good.replace("\"openedOn\": \"2026-01-01\"", "\"openedOn\": \"2026-02-01\"") to
                "portfolio.accounts[0].postings[0].on: 2026-01-15 precedes initialState.openedOn 2026-02-01",
            good.replace("\"100.00\"", "1e99999999999") to "portfolio is not valid JSON",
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

    private fun withState(member: String) =
        good.replace("\"openedOn\": \"2026-01-01\"}", "\"openedOn\": \"2026-01-01\", $member}")

    @Test
    fun `decimals outside monetary bounds are rejected before any arithmetic`() {
        val cases = mapOf(
            good.replace("\"100.00\"", "1e999999999") to "portfolio is not valid JSON: number out of range",
            good.replace("\"100.00\"", "\"${"0".repeat(100)}1\"") to
                "portfolio.accounts[0].postings[0].amount: number out of range",
            good.replace("\"100.00\"", "\"1E+5\"") to "portfolio.accounts[0].postings[0].amount: scale",
            good.replace("\"100.00\"", "\"0.0000000000001\"") to "portfolio.accounts[0].postings[0].amount: scale 13",
            good.replace("\"100.00\"", "\"1234567890123456789.00\"") to "integer digits",
            good.replace("\"100.00\"", "\"-5.00\"") to "portfolio.accounts[0].postings[0].amount must not be negative",
            good.replace("\"500.00\"", "\"5e-999999999\"") to "portfolio.accounts[0].initialState.balance: scale",
            good.replace("\"2.50\"", "\"1e400\"") to "portfolio.materialityThreshold: scale",
            withState("\"events\": [{\"kind\": \"DEPOSIT\", \"at\": \"2026-01-01\", \"amount\": \"1e400\"}]") to
                "portfolio.accounts[0].initialState.events[0].amount: scale",
            withState("\"balanceSamples\": [{\"on\": \"2026-01-01\", \"balance\": \"1e400\"}]") to
                "portfolio.accounts[0].initialState.balanceSamples[0].balance: scale",
            withState("\"parameters\": {\"interest.rate\": \"1e400\"}") to
                "portfolio.accounts[0].initialState.parameters.interest.rate: scale",
        )
        cases.forEach { (doc, message) ->
            assertThatThrownBy { BehaviouralDiffInput.parse(doc) }
                .describedAs(message)
                .isInstanceOf(ProductInputException::class.java)
                .hasMessageContaining(message)
        }
    }

    @Test
    fun `the work budget is enforced before any replay, naming the limit`() {
        val account = "{\"id\": \"x%d\", \"initialState\": {\"currency\": \"EUR\", \"balance\": \"1\", " +
            "\"openedOn\": \"2026-01-01\"}, \"postings\": []}"
        fun doc(accounts: Int, to: String = "2026-12-31") =
            "{\"range\": {\"from\": \"2026-01-01\", \"to\": \"$to\", \"zone\": \"UTC\"}, \"accounts\": [" +
                (0 until accounts).joinToString(",") { account.format(it) } + "]}"
        // 600 accounts x 365 days = 219 000 account-days; 500 x 365 = 182 500 is inside the budget.
        assertThatThrownBy { BehaviouralDiffInput.parse(doc(600)) }
            .isInstanceOf(ProductInputException::class.java).hasMessageContaining("MAX_ACCOUNT_DAYS")
        assertThat(BehaviouralDiffInput.parse(doc(500)).portfolio.accounts).hasSize(500)
        assertThatThrownBy { BehaviouralDiffInput.parse(" ".repeat(BehaviouralDiffInput.MAX_DOCUMENT_CHARS + 1)) }
            .isInstanceOf(ProductInputException::class.java).hasMessageContaining("MAX_DOCUMENT_CHARS")
        assertThatThrownBy { BehaviouralDiffInput.parse(doc(1, to = "2036-12-31")) }
            .isInstanceOf(ProductInputException::class.java).hasMessageContaining("MAX_RANGE_DAYS")
        val posting = "{\"on\": \"2026-01-02\", \"kind\": \"DEPOSIT\", \"direction\": \"CREDIT\", \"amount\": \"1\"}"
        val many = good.replace(
            "\"postings\": [{\"on\": \"2026-01-15\", \"kind\": \"DEPOSIT\", \"direction\": \"CREDIT\", \"amount\": \"100.00\"}]",
            "\"postings\": [" + List(1_001) { posting }.joinToString(",") + "]",
        )
        assertThat(many).isNotEqualTo(good)
        assertThatThrownBy { BehaviouralDiffInput.parse(many) }
            .isInstanceOf(ProductInputException::class.java).hasMessageContaining("MAX_POSTINGS_PER_ACCOUNT")
    }

    @Test
    fun `the diff is the canonical ProductBehaviourDiff and identical revisions are identical`() {
        val rev = IrFixtures.savings()
        val rendered = BehaviouralDiffInput.run(rev, rev, good, IrFixtures.StubArithmetic)
        val canonical = ProductBehaviourDiff(ProductInterpreter(IrFixtures.StubArithmetic)).let { d ->
            val p = BehaviouralDiffInput.parse(good)
            d.diff(rev, rev, p.portfolio, p.range, p.options).canonicalJson
        }
        assertThat(rendered.ok).isTrue()
        assertThat(rendered.text).isEqualTo(canonical).contains("\"identical\":true", "\"valid\":true")
    }

    @Test
    fun `a diff that is not valid renders as an error, never as a result`() {
        val rev = IrFixtures.savings()
        val unconserved = BehaviouralDiffInput.Engine { a, b, i ->
            ProductBehaviourDiff(ProductInterpreter(IrFixtures.StubArithmetic))
                .diff(a, b, i.portfolio, i.range, i.options).tree + ("valid" to false)
        }
        val rendered = BehaviouralDiffInput.run(rev, rev, good, IrFixtures.StubArithmetic, unconserved)
        assertThat(rendered.ok).isFalse()
        assertThat(rendered.text).startsWith("{\"conservation\":").contains("\"ok\":false", "not valid")
            .doesNotContain("\"schema\"")
    }
}
