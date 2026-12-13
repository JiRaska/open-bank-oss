// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.ir

import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.WaiveOperator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * IR v2 monotonicity (#14210): the pinned counterexamples and what the static check must say about
 * them. The generated property over the production arithmetic is
 * `ProductIrV2MonotonicityPropertyTest` in openbank-libs-finance.
 */
class ProductIrV2MonotonicityTest {

    private val interpreter = IrFixtures.interpreter
    private val savingsV2 = ProductIrParser.parse(IrFixtures.resource("savings-v2.json"))
    private val below40k = Predicate.Comparison(WaiveAttribute.BALANCE, WaiveOperator.LT, BigDecimal("40000.00"))
    private val lo = BigDecimal("39999.99")
    private val hi = BigDecimal("40000.00")

    private fun accrual(rev: ProductRevisionIr, balance: BigDecimal, event: ProductEvent): BigDecimal =
        interpreter.evaluate(rev, IrFixtures.state(balance = balance.toPlainString()), event, IrFixtures.clock)
            .filterIsInstance<Instruction.Post>()
            .filter { it.narrative.endsWith("interest accrual") }
            .fold(BigDecimal.ZERO) { acc, p -> acc + p.lines.first().amount }

    /** onClose runs [actions] in order; the maintenance fee is waived below 40 000. */
    private fun closing(vararg actions: Action, irVersion: Int = 2): ProductRevisionIr {
        val rev = if (irVersion == 2) savingsV2 else IrFixtures.savings()
        return rev.copy(
            fees = rev.fees.map { it.copy(waiver = below40k) },
            hooks = rev.hooks + (
                Hook.ON_CLOSE to actions.mapIndexed { i, a -> HookRule("close.r$i", null, null, a) }
                ),
        )
    }

    @Test
    fun `a v2 bonus below a threshold accrues less one cent above it, and is flagged`() {
        val rev = savingsV2.copy(
            interest = savingsV2.interest!!.copy(bonus = BonusRate("interest.bonus", BigDecimal("0.0100"), below40k)),
        )
        val accrue = ProductEvent(Hook.SCHEDULED, tag = "ACCRUAL")
        assertThat(accrual(rev, lo, accrue)).isGreaterThan(accrual(rev, hi, accrue))
        assertThat(ProductMonotonicity.findings(rev)).singleElement().extracting { it.ruleId }
            .isEqualTo("interest.bonus")
    }

    @Test
    fun `a v2 fee waived below a threshold, charged before an accrual, lowers the base only above it`() {
        val rev = closing(Action.ChargeFee("fee.maintenance"), Action.AccrueInterest)
        val close = ProductEvent(Hook.ON_CLOSE)
        assertThat(accrual(rev, lo, close)).isGreaterThan(accrual(rev, hi, close))
        assertThat(ProductMonotonicity.findings(rev)).singleElement().satisfies({
            assertThat(it.ruleId).isEqualTo("close.r0")
            assertThat(it.message).contains("waived by BALANCE < 40000.00")
        })
    }

    @Test
    fun `the same fee after the accrual, or under v1, does not move the accrual base and is not flagged`() {
        val close = ProductEvent(Hook.ON_CLOSE)
        val after = closing(Action.AccrueInterest, Action.ChargeFee("fee.maintenance"))
        assertThat(accrual(after, lo, close)).isLessThanOrEqualTo(accrual(after, hi, close))
        assertThat(ProductMonotonicity.findings(after)).isEmpty()

        // v1 accrues on the snapshot balance, so a fee earlier in the evaluation cannot reach the base.
        val v1 = closing(Action.ChargeFee("fee.maintenance"), Action.AccrueInterest, irVersion = 1)
        assertThat(accrual(v1, lo, close)).isLessThanOrEqualTo(accrual(v1, hi, close))
        assertThat(ProductMonotonicity.findings(v1)).isEmpty()
    }

    @Test
    fun `a gated fee or capitalisation before an accrual is flagged by the direction that moves the base`() {
        val atLeast40k = Predicate.Comparison(WaiveAttribute.BALANCE, WaiveOperator.GTE, BigDecimal("40000.00"))
        fun gated(p: Predicate, a: Action) = savingsV2.copy(
            fees = savingsV2.fees.map { it.copy(waiver = null) },
            hooks = savingsV2.hooks + (
                Hook.ON_CLOSE to listOf(
                    HookRule("close.gated", null, p, a),
                    HookRule("close.accrue", null, null, Action.AccrueInterest),
                )
                ),
        )
        // A fee charged only above 40 000 lowers the base above it; one charged only below does not.
        assertThat(ProductMonotonicity.findings(gated(atLeast40k, Action.ChargeFee("fee.maintenance")))).hasSize(1)
        assertThat(ProductMonotonicity.findings(gated(below40k, Action.ChargeFee("fee.maintenance")))).isEmpty()
        // A capitalisation only below 40 000 raises the base below it; one only above does not.
        assertThat(ProductMonotonicity.findings(gated(below40k, Action.CapitaliseInterest))).hasSize(1)
        assertThat(ProductMonotonicity.findings(gated(atLeast40k, Action.CapitaliseInterest))).isEmpty()
    }

    @Test
    fun `a Reject gated above a threshold discards the accrual of its evaluation, in v1 and v2, and is flagged`() {
        val above40k = Predicate.Comparison(WaiveAttribute.BALANCE, WaiveOperator.GT, BigDecimal("40000.00"))
        val pre = ProductEvent(
            Hook.PRE_POSTING,
            posting = Posting(EventKind.DEPOSIT, PostingDirection.CREDIT, BigDecimal("1.00")),
        )
        for (rev in listOf(savingsV2, IrFixtures.savings())) {
            val gated = rev.copy(
                hooks = rev.hooks + (
                    Hook.PRE_POSTING to listOf(
                        HookRule("pre.reject", null, above40k, Action.Reject("LIMIT")),
                        HookRule("pre.accrue", null, null, Action.AccrueInterest),
                    )
                    ),
            )
            val lower = BigDecimal("40000.00")
            val higher = BigDecimal("40000.01")
            assertThat(accrual(gated, lower, pre)).describedAs("v${rev.irVersion}").isPositive()
            assertThat(accrual(gated, higher, pre)).describedAs("v${rev.irVersion}").isZero()
            assertThat(ProductMonotonicity.findings(gated)).extracting<String> { it.ruleId }
                .containsExactly("pre.reject")
        }
    }

    @Test
    fun `the v2 parser accepts a falling tier and a falling gate - the check is advice, not validation`() {
        val json = IrFixtures.resource("savings-v2.json")
            .replace("\"operator\": \"GTE\", \"amount\": \"1000.00\"", "\"operator\": \"LT\", \"amount\": \"1000.00\"")
        val falling = ProductIrParser.parse(json)
        assertThat(falling.irVersion).isEqualTo(2)
        assertThat(ProductMonotonicity.findings(falling)).extracting<String> { it.message }
            .containsExactly("bonus is gated by balanceMin(30d) < 1000.00")

        val tiered = ProductIrParser.parse(
            """
            { "irVersion": 2, "productCode": "T", "currency": "EUR",
              "interest": { "ruleId": "interest.base", "rateType": "TIERED",
                "dayCount": "ACT_365_FIXED", "accrualCadence": "DAILY", "capitalisationCadence": "MONTHLY",
                "accrualRounding": "INTEREST_ACCRUAL", "postingRounding": "LEDGER_POSTING", "tiers": [
                { "from": "0", "to": "1000", "rate": "0.03" }, { "from": "1000", "rate": "0.01" } ] },
              "hooks": {} }
            """.trimIndent(),
        )
        assertThat(ProductMonotonicity.findings(tiered)).singleElement().extracting { it.message }.asString()
            .startsWith("tier 1 rate")
    }
}
