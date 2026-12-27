// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.testing.product

import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.WaiveOperator
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.HookRule
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.Predicate
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal

/** Every committed golden scenario passes against the one interpreter with the production arithmetic. */
class GoldenScenariosTest {

    private val runner = GoldenScenarioRunner()

    @Test
    fun `a rule after repayment sees the unchanged deposit balance`() {
        val scenario = GoldenScenarios.load("v2-loan-repayment-allocation.json")
        val rule = HookRule(
            "post.balance",
            null,
            Predicate.Comparison(WaiveAttribute.BALANCE, WaiveOperator.EQ, BigDecimal.ZERO, currency = "EUR"),
            Action.Notify("balance.zero", emptyMap()),
        )
        val revision = scenario.revision.copy(hooks = scenario.revision.hooks + (Hook.POST_POSTING to listOf(rule)))
        val first = scenario.steps.first()
        val steps = listOf(first, first.copy(event = first.event.copy(hook = Hook.POST_POSTING)))
        val results = runner.run(scenario.copy(revision = revision, steps = steps))
        assertThat(results[0].instructions.filterIsInstance<Instruction.Post>()).isNotEmpty
        assertThat(results[1].instructions.filterIsInstance<Instruction.Notify>().map { it.templateId })
            .contains("balance.zero")
        val wrongRule = rule.copy(
            whenPredicate = Predicate.Comparison(
                WaiveAttribute.BALANCE,
                WaiveOperator.EQ,
                BigDecimal.TEN,
                currency = "EUR",
            ),
        )
        val wrongHooks = scenario.revision.hooks + (Hook.POST_POSTING to listOf(wrongRule))
        val wrongRevision = scenario.revision.copy(hooks = wrongHooks)
        val wrongResult = runner.run(scenario.copy(revision = wrongRevision, steps = steps))
        assertThat(wrongResult[1].instructions.filterIsInstance<Instruction.Notify>()).isEmpty()
    }

    @TestFactory
    fun `golden scenarios`() = GoldenScenarios.names().map { name ->
        DynamicTest.dynamicTest(name) { runner.assertPasses(GoldenScenarios.load(name)) }
    }

    @Test
    fun `the golden set covers the six behaviours ADR-0352 phase 1 names`() {
        val names = GoldenScenarios.names()
        assertThat(names).hasSizeGreaterThanOrEqualTo(6)
        assertThat(names.joinToString()).contains("fixed", "tiered", "bonus", "fee", "term-deposit", "reject")
        assertThat(GoldenScenarios.all().map { it.revision.revisionHash }).doesNotHaveDuplicates()
    }

    @Test
    fun `the runner reports a wrong expectation with both byte forms`() {
        val scenario = GoldenScenarios.load("preposting-reject-insufficient-funds.json")
        val broken = scenario.copy(
            steps = scenario.steps.mapIndexed { i, s ->
                if (i ==
                    0
                ) {
                    s.copy(expectedCanonical = "[]")
                } else {
                    s
                }
            },
        )
        val error = runCatching { runner.assertPasses(broken) }.exceptionOrNull()
        assertThat(error).isInstanceOf(AssertionError::class.java)
        assertThat(error!!.message).contains("step 0", "expected []", "actual   [{").contains("INSUFFICIENT_FUNDS")
    }

    @Test
    fun `a loan scenario that does not state every due component is refused`() {
        val json = checkNotNull(javaClass.getResourceAsStream("/product-golden/v2-loan-repayment-allocation.json"))
            .readBytes().toString(Charsets.UTF_8)
        assertThat(GoldenScenario.parse(json).initialState.loanDue).isNotNull()
        for (wrong in listOf("\"intrest\": \"20.00\"", "\"interest\": null")) {
            val broken = json.replace("\"interest\": \"20.00\"", wrong)
            assertThat(broken).isNotEqualTo(json)
            assertThatThrownBy { GoldenScenario.parse(broken) }.hasMessageContaining("loanDue needs exactly")
        }
    }

    @Test
    fun `a step that is rejected does not apply its posting, an accepted one does`() {
        val results = runner.run(GoldenScenarios.load("preposting-reject-insufficient-funds.json"))
        assertThat(results.map { it.matches }).containsOnly(true)
        // 60 over a balance of 50 is still rejected, so the rejected 150 was never applied
        assertThat(results[2].instructions).hasSize(1)
    }
}
