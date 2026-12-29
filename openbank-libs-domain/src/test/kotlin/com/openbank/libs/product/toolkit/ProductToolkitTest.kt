// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.WaiveOperator
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.HookRule
import com.openbank.libs.product.ir.IrFixtures
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductIrValidationException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/** The facade behind both `obp` and the MCP product tools (ADR-0352 §11-§12). Negative cases first. */
class ProductToolkitTest {

    private val rev = IrFixtures.savings()

    private val portfolio = """
        {"zone":"UTC","accounts":[{"id":"a1",
          "state":{"currency":"EUR","balance":"500.00","openedOn":"2026-01-01"},
          "steps":[{"at":"2026-01-05T23:00:00Z","hook":"scheduled","tag":"ACCRUAL"},
                   {"at":"2026-02-05T23:00:00Z","hook":"scheduled","tag":"ACCRUAL"}]}]}
    """.trimIndent()

    @Test
    fun `lint reports a duplicate ruleId and an unknown key as problems, never as ok`() {
        val dup = IrFixtures.savingsJson.replace("\"scheduled.fee\"", "\"scheduled.accrue\"")
        val report = ProductToolkit.lint(dup)
        assertThat(report["ok"]).isEqualTo(false)
        assertThat(report.toString()).contains("duplicate ruleId")
        assertThat(ProductToolkit.lint("{\"irVersion\":1,\"bogus\":true}")["ok"]).isEqualTo(false)
    }

    @Test
    fun `simulate rejects a fixture decimal outside the bounds`() {
        listOf("\"1e1000\"", "1e1000", "\"5e-1000\"", "\"${"0".repeat(100)}1\"").forEach {
            val fixture = portfolio.replace("\"500.00\"", it)
            assertThatThrownBy { ProductToolkit.simulate(rev, fixture, IrFixtures.StubArithmetic) }
                .describedAs(it)
                .isInstanceOf(ProductInputException::class.java)
                .hasMessageContaining("number out of range")
        }
    }

    @Test
    fun `an echoed value cannot carry an unbounded or non-string value`() {
        listOf("1e1000", "7", "{}").forEach {
            assertThatThrownBy {
                ProductToolkit.simulate(rev, portfolio.replace("\"a1\"", it), IrFixtures.StubArithmetic)
            }
                .describedAs(it)
                .isInstanceOf(ProductInputException::class.java)
            assertThatThrownBy { ProductToolkit.explainInstruction(rev, "{\"ruleId\":\"x\",\"type\":$it}") }
                .describedAs(it)
                .isInstanceOf(ProductInputException::class.java)
        }
    }

    @Test
    fun `lint of a valid document carries its hash and ruleId count`() {
        val report = ProductToolkit.lint(IrFixtures.savingsJson)
        assertThat(report["ok"]).isEqualTo(true)
        assertThat(report["revisionHash"]).isEqualTo(rev.revisionHash)
        assertThat(report["ruleIds"] as Int).isEqualTo(ProductToolkit.ruleIdPaths(rev).size).isPositive()
    }

    @Test
    fun `compile refuses an invalid document and canonicalises a valid one, deterministically`() {
        assertThatThrownBy { ProductToolkit.compile("{}") }.isInstanceOf(ProductIrValidationException::class.java)
        val pretty = IrJson.parse(IrFixtures.savingsJson).toString() // not canonical text
        assertThat(pretty).isNotEqualTo(ProductToolkit.compile(rev).canonicalJson)
        val a = ProductToolkit.compile(IrFixtures.savingsJson)
        val b = ProductToolkit.compile(IrFixtures.savingsJson)
        assertThat(a).isEqualTo(b)
        assertThat(a.revisionHash).isEqualTo(rev.revisionHash)
        assertThat(CanonicalJson.write(a.tree())).isEqualTo(CanonicalJson.write(b.tree()))
    }

    @Test
    fun `simulate rejects a malformed fixture and an unknown hook`() {
        assertThatThrownBy { ProductToolkit.simulate(rev, "[]", IrFixtures.StubArithmetic) }
            .isInstanceOf(IllegalArgumentException::class.java)
        // Malformed JSON is an argument error, never mistaken for an invalid revision.
        assertThatThrownBy { ProductToolkit.simulate(rev, "{not json", IrFixtures.StubArithmetic) }
            .isExactlyInstanceOf(ProductInputException::class.java)
            .hasMessageContaining("portfolio is not valid JSON")
        val badHook = portfolio.replace("\"scheduled\"", "\"nope\"")
        assertThatThrownBy { ProductToolkit.simulate(rev, badHook, IrFixtures.StubArithmetic) }
            .isInstanceOf(ProductInputException::class.java)
            .hasMessageContaining("unknown hook")
        // A missing field is input, too — not a NoSuchElementException leaking out of the parser.
        assertThatThrownBy {
            ProductToolkit.simulate(rev, portfolio.replace("\"at\"", "\"when\""), IrFixtures.StubArithmetic)
        }
            .isInstanceOf(ProductInputException::class.java)
        // An arithmetic (evaluation) failure is NOT an input error: it surfaces as itself.
        val broken = object : com.openbank.libs.product.ir.ProductArithmetic by IrFixtures.StubArithmetic {
            override fun dailyAccrual(
                balance: java.math.BigDecimal,
                annualRate: java.math.BigDecimal,
                dayCount: com.openbank.libs.product.ir.IrDayCount,
                date: java.time.LocalDate,
                accrualRounding: com.openbank.libs.domain.money.RoundingPolicy,
            ): java.math.BigDecimal = throw IllegalArgumentException("interpreter defect")
        }
        assertThatThrownBy { ProductToolkit.simulate(rev, portfolio, broken) }
            .isNotInstanceOf(ProductInputException::class.java)
            .hasMessage("interpreter defect")
    }

    @Test
    fun `simulate splits a repayment and refuses a loan fixture that does not state every due component`() {
        val loan = ProductIrParser.parse(IrFixtures.resource("loan-v2.json"))
        val due = """"loanDue":{"fees":"0","penalty":"0","interest":"20.00","principal":"80.00"}"""
        val fixture = postingPortfolio(postingStep("prePosting")).replace("\"balance\"", "$due,\"balance\"")
        assertThat(ProductToolkit.simulate(loan, fixture, IrFixtures.StubArithmetic).toString())
            .contains("LOAN_INTEREST_RECEIVABLE", "LOAN_PRINCIPAL_RECEIVABLE")
        val interest = "\"interest\":\"20.00\","
        for (wrong in listOf("", "\"intrest\":\"20.00\",", "\"interest\":null,", "$interest\"tax\":\"1\",")) {
            assertThatThrownBy {
                ProductToolkit.simulate(loan, fixture.replace(interest, wrong), IrFixtures.StubArithmetic)
            }.isInstanceOf(ProductInputException::class.java).hasMessageContaining("loanDue needs exactly")
        }
        assertThatThrownBy {
            ProductToolkit.simulate(loan, fixture.replace(due, "\"loanDue\":5"), IrFixtures.StubArithmetic)
        }.isInstanceOf(ProductInputException::class.java).hasMessageContaining("loanDue must be an object")
        val huge = fixture.replace(interest, "\"interest\":\"1e1000\",")
        assertThatThrownBy { ProductToolkit.simulate(loan, huge, IrFixtures.StubArithmetic) }
            .isInstanceOf(ProductInputException::class.java).hasMessageContaining("out of range")
    }

    @Test
    fun `a post posting balance rule sees no deposit increase after a loan repayment`() {
        val loan = ProductIrParser.parse(IrFixtures.resource("loan-v2.json"))
        val rule = HookRule(
            "post.balance",
            null,
            Predicate.Comparison(WaiveAttribute.BALANCE, WaiveOperator.EQ, BigDecimal.ZERO, currency = "EUR"),
            Action.Notify("balance.zero", emptyMap()),
        )
        val revision = loan.copy(hooks = loan.hooks + (Hook.POST_POSTING to listOf(rule)))
        val due = """"loanDue":{"fees":"0","penalty":"0","interest":"20","principal":"80"}"""
        val fixture = postingPortfolio(postingStep("prePosting"), postingStep("postPosting"))
            .replace("\"500.00\"", "\"0.00\"")
            .replace("\"balance\"", "$due,\"balance\"")
        val result = ProductToolkit.simulate(revision, fixture, IrFixtures.StubArithmetic).toString()
        assertThat(result).contains("LOAN_INTEREST_RECEIVABLE", "balance.zero")
        val wrongBalance = rule.copy(
            whenPredicate = Predicate.Comparison(
                WaiveAttribute.BALANCE,
                WaiveOperator.EQ,
                BigDecimal("50"),
                currency = "EUR",
            ),
        )
        val wrongRevision = loan.copy(hooks = loan.hooks + (Hook.POST_POSTING to listOf(wrongBalance)))
        assertThat(ProductToolkit.simulate(wrongRevision, fixture, IrFixtures.StubArithmetic).toString())
            .doesNotContain("balance.zero")
    }

    private fun postingPortfolio(vararg steps: String) = """
        {"zone":"UTC","accounts":[{"id":"a1",
          "state":{"currency":"EUR","balance":"500.00","openedOn":"2026-01-01"},
          "steps":[${steps.joinToString(",")}]}]}
    """.trimIndent()

    private fun postingStep(hook: String, amount: String = "50.00", at: String = "2026-01-05T10:00:00Z") =
        """{"at":"$at","hook":"$hook","posting":{"kind":"DEPOSIT","direction":"CREDIT","amount":"$amount"}}"""

    private val revisions = listOf(rev, ProductIrParser.parse(IrFixtures.resource("savings-v2.json")))

    @Test
    fun `simulate refuses a postPosting step whose posting was never accepted on prePosting, for v1 and v2`() {
        for (r in revisions) {
            val lone = postingPortfolio(postingStep("postPosting"))
            assertThatThrownBy { ProductToolkit.simulate(r, lone, IrFixtures.StubArithmetic) }
                .isInstanceOf(ProductInputException::class.java)
                .hasMessageContaining("must directly follow the accepted prePosting step of the same posting")
            val different = postingPortfolio(postingStep("prePosting"), postingStep("postPosting", amount = "60.00"))
            assertThatThrownBy { ProductToolkit.simulate(r, different, IrFixtures.StubArithmetic) }
                .isInstanceOf(ProductInputException::class.java)
            // The prePosting fell outside the window: the postPosting would see a pre-posting balance.
            val pair = postingPortfolio(
                postingStep("prePosting", at = "2026-01-05T10:00:00Z"),
                postingStep("postPosting", at = "2026-01-05T10:00:01Z"),
            )
            assertThatThrownBy {
                ProductToolkit.simulate(
                    r,
                    pair,
                    IrFixtures.StubArithmetic,
                    from = Instant.parse("2026-01-05T10:00:01Z"),
                )
            }.isInstanceOf(ProductInputException::class.java)
        }
    }

    @Test
    fun `simulate evaluates prePosting then postPosting of one posting, for v1 and v2`() {
        for (r in revisions) {
            val pair = postingPortfolio(
                postingStep("prePosting", at = "2026-01-05T10:00:00Z"),
                postingStep("postPosting", at = "2026-01-05T10:00:01Z"),
            )
            val out = ProductToolkit.simulate(r, pair, IrFixtures.StubArithmetic)

            @Suppress("UNCHECKED_CAST")
            val steps = ((out["accounts"] as List<Map<String, Any?>>).single()["steps"] as List<*>)
            assertThat(steps).hasSize(2)
            // A postPosting step without a posting stays accepted as before.
            val bare = postingPortfolio("""{"at":"2026-01-05T10:00:00Z","hook":"postPosting"}""")
            assertThat(ProductToolkit.simulate(r, bare, IrFixtures.StubArithmetic)["ok"]).isEqualTo(true)
        }
    }

    @Test
    fun `simulate replays steps inside the window only and is byte-deterministic`() {
        val all = CanonicalJson.write(ProductToolkit.simulate(rev, portfolio, IrFixtures.StubArithmetic))
        assertThat(all).contains("\"ruleId\":\"interest.base\"", rev.revisionHash)
        assertThat(
            all,
        ).isEqualTo(CanonicalJson.write(ProductToolkit.simulate(rev, portfolio, IrFixtures.StubArithmetic)))
        val window = ProductToolkit.simulate(
            rev,
            portfolio,
            IrFixtures.StubArithmetic,
            from = Instant.parse("2026-02-01T00:00:00Z"),
            to = Instant.parse("2026-03-01T00:00:00Z"),
        )

        @Suppress("UNCHECKED_CAST")
        val steps = ((window["accounts"] as List<Map<String, Any?>>).single()["steps"] as List<*>)
        assertThat(steps).hasSize(1)
    }

    @Test
    fun `explain refuses an unknown rule and a foreign instruction, maps a known one to its IR pointer`() {
        assertThat(ProductToolkit.explainRule(rev, "no.such.rule")["ok"]).isEqualTo(false)
        val foreign = """{"ruleId":"scheduled.fee","revisionHash":"${"0".repeat(64)}","kind":"POST"}"""
        assertThat(
            ProductToolkit.explainInstruction(rev, foreign)["message"].toString(),
        ).contains("not ${rev.revisionHash}")
        assertThat(ProductToolkit.explainInstruction(rev, "{}")["ok"]).isEqualTo(false)

        val hit = ProductToolkit.explainRule(rev, "scheduled.fee") { "Dsl.kt:7" }
        assertThat(hit["irPath"]).isEqualTo("/hooks/scheduled/2")
        assertThat(hit["source"]).isEqualTo("Dsl.kt:7")
        val own = """{"ruleId":"scheduled.fee","revisionHash":"${rev.revisionHash}","kind":"POST"}"""
        assertThat(ProductToolkit.explainInstruction(rev, own)["irPath"]).isEqualTo("/hooks/scheduled/2")
    }

    @Test
    fun `a proposal plan refuses a non-UUID offering and never publishes`() {
        assertThatThrownBy { ProductToolkit.proposalPlan(rev, "x", emptyMap()) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val plan = ProductToolkit.proposalPlan(
            rev,
            "00000000-0000-0000-0000-0000000000a1",
            mapOf("id" to "deposit", "version" to 1),
        )
        assertThat(plan["publishes"]).isEqualTo(false)
        assertThat(plan["path"]).isEqualTo("/api/v2/offerings/00000000-0000-0000-0000-0000000000a1/revisions")
        assertThat(plan["path"].toString()).doesNotContain("publish")
    }
}
