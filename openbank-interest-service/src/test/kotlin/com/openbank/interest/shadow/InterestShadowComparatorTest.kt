// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.shadow

import com.openbank.interest.application.usecase.InterestShadowComparator
import com.openbank.interest.application.usecase.InterestShadowResult
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.IrLimits
import com.openbank.libs.product.ir.ProductInterpreter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** The pure mapping from a legacy interest row to an IR decision (ADR-0352 phase 3). Negative cases first. */
class InterestShadowComparatorTest {

    private val comparator = InterestShadowComparator(ProductInterpreter(FinanceProductArithmetic))

    @Test
    fun `a revision with a deliberately different rate DIVERGES from the legacy accrual`() {
        // Legacy accrued 250000.00 at 3.00 % ACT/365 = 20.547950. The IR says 3.10 %.
        val results = comparator.compare(
            ShadowFixtures.parse(ShadowFixtures.withRate("0.0310000000")),
            ShadowFixtures.accrual("250000.00", "20.547950"),
        )
        val compared = results.single() as InterestShadowResult.Compared
        assertThat(compared.diverged).isTrue()
        assertThat(compared.ruleId).isEqualTo("interest.base")
        assertThat(compared.irAmount).isEqualByComparingTo("21.232875")
    }

    @Test
    fun `one unit in the sixth decimal is a divergence - there is no tolerance`() {
        val compared = comparator.compare(ShadowFixtures.parse(), ShadowFixtures.accrual("250000.00", "20.547951"))
            .single() as InterestShadowResult.Compared
        assertThat(compared.diverged).isTrue()
    }

    @Test
    fun `the reference product agrees with the legacy accrual and capitalisation`() {
        val accrual = comparator.compare(ShadowFixtures.parse(), ShadowFixtures.accrual("250000.00", "20.547950"))
        assertThat(accrual).containsExactly(
            InterestShadowResult.Compared("interest.base", false, BigDecimal("20.547950"), BigDecimal("20.547950")),
        )
        // Gross only: 41.095900 rounds to 41.10; the 6 CZK withheld is outside IR v1 and not compared.
        val cap = comparator.compare(ShadowFixtures.parse(), ShadowFixtures.capitalization("41.095900", "41.10", "6"))
            .single() as InterestShadowResult.Compared
        assertThat(cap.ruleId).isEqualTo("scheduled.capitalise")
        assertThat(cap.diverged).isFalse()
        assertThat(cap.irAmount).isEqualByComparingTo("41.10")
    }

    @Test
    fun `a capitalisation whose gross differs is a divergence`() {
        val cap = comparator.compare(ShadowFixtures.parse(), ShadowFixtures.capitalization("41.095900", "41.09"))
            .single() as InterestShadowResult.Compared
        assertThat(cap.diverged).isTrue()
    }

    @Test
    fun `without a capitalise rule only a zero total is comparable, and any accrued total stays unmapped`() {
        assertThat(InterestShadowComparator.NO_CAPITALISE_RULE).doesNotMatch(IrLimits.RULE_ID_PATTERN.toPattern())
        val noRule = ShadowFixtures.parse(ShadowFixtures.withoutCapitaliseRule())
        assertThat(comparator.compare(noRule, ShadowFixtures.capitalization("0.000000", "0.00")))
            .containsExactly(
                InterestShadowResult.Compared("_no-capitalise-rule", false, BigDecimal("0.00"), BigDecimal.ZERO),
            )
        // The smallest accrual still has no home in the IR, even though its gross rounds to zero.
        for (total in listOf("0.000001", "41.095900", "-0.000001")) {
            assertThat(comparator.compare(noRule, ShadowFixtures.capitalization(total, "0.00")))
                .containsExactly(InterestShadowResult.Unmapped("capitalise-rule"))
        }
        // Legacy paying out on a zero total is a divergence, not agreement.
        val paid = comparator.compare(noRule, ShadowFixtures.capitalization("0.000000", "0.01"))
            .single() as InterestShadowResult.Compared
        assertThat(paid.diverged).isTrue()
    }

    @Test
    fun `a conditional capitalise rule is unmapped whether or not its condition would hold`() {
        for (threshold in listOf("0.0000", "1000000.0000")) {
            val conditional = ShadowFixtures.parse(ShadowFixtures.withConditionalCapitalise(threshold))
            for (total in listOf("41.095900", "0.000000")) {
                assertThat(comparator.compare(conditional, ShadowFixtures.capitalization(total, "0.00")))
                    .containsExactly(InterestShadowResult.Unmapped("conditional-capitalise"))
            }
        }
    }

    @Test
    fun `a conditional accrue rule is unmapped, because its condition may read what interest does not supply`() {
        assertThat(
            comparator.compare(
                ShadowFixtures.parse(ShadowFixtures.withConditionalAccrue()),
                ShadowFixtures.accrual("250000.00", "20.547950"),
            ),
        ).containsExactly(InterestShadowResult.Unmapped("conditional-accrue"))
    }

    @Test
    fun `a rule that shares its trigger or rounds differently is unmapped, for the accrual and the capitalisation`() {
        val cap = ShadowFixtures.capitalization("41.095900", "41.10")
        val accrual = ShadowFixtures.accrual("250000.00", "20.547950")
        val shared = ShadowFixtures.parse(ShadowFixtures.withMatureBeforeCapitalise())
        assertThat(comparator.compare(shared, cap)).containsExactly(InterestShadowResult.Unmapped("shared-trigger"))
        // The same product accrues on a trigger of its own, so its accrual is still compared.
        assertThat(comparator.compare(shared, accrual).single())
            .isInstanceOf(InterestShadowResult.Compared::class.java)
        val drained = ShadowFixtures.parse(ShadowFixtures.withMatureBeforeCapitalise("ACCRUAL"))
        assertThat(comparator.compare(drained, accrual))
            .containsExactly(InterestShadowResult.Unmapped("shared-trigger"))

        val v2 = ShadowFixtures.SAVINGS_CZK.replace("\"irVersion\":1", "\"irVersion\":2")
        val roundings = mapOf(
            "posting-rounding" to v2.replace("LEDGER_POSTING", "TAX_WITHHOLDING"),
            "accrual-rounding" to v2.replace("\"INTEREST_ACCRUAL\"", "\"TAX_WITHHOLDING\""),
            "capitalisation-rounding" to
                v2.replace("\"dayCount\"", "\"capitalisationRounding\":\"DOWN\",\"dayCount\""),
        )
        for ((what, ir) in roundings) {
            for (legacy in listOf(cap, accrual)) {
                assertThat(comparator.compare(ShadowFixtures.parse(ir), legacy))
                    .containsExactly(InterestShadowResult.Unmapped(what))
            }
        }
    }

    @Test
    fun `a notification on the same trigger is compared, a second interest rule after the first is not`() {
        fun last(action: String, trigger: String) = ShadowFixtures.parse(
            ShadowFixtures.withLastRule("{\"action\":$action,\"ruleId\":\"scheduled.last\",\"trigger\":\"$trigger\"}"),
        )
        val notify = "{\"templateId\":\"interest-posted\",\"type\":\"NOTIFY\",\"variables\":{}}"
        val cap = ShadowFixtures.capitalization("41.095900", "41.10")
        val accrual = ShadowFixtures.accrual("250000.00", "20.547950")
        for ((trigger, legacy) in listOf("ACCRUAL" to accrual, "CAPITALISATION" to cap)) {
            assertThat(comparator.compare(last(notify, trigger), legacy).single())
                .isInstanceOfSatisfying(InterestShadowResult.Compared::class.java) { assertThat(it.diverged).isFalse() }
            assertThat(comparator.compare(last("{\"type\":\"ACCRUE_INTEREST\"}", trigger), legacy))
                .containsExactly(InterestShadowResult.Unmapped("shared-trigger"))
        }
    }

    @Test
    fun `an operator override rate is not the revision's decision and is never compared`() {
        assertThat(
            comparator.compare(
                ShadowFixtures.parse(),
                ShadowFixtures.accrual("1.00", "9.999999", decidedByPin = false),
            ),
        )
            .containsExactly(InterestShadowResult.Unmapped("override-rate"))
    }

    @Test
    fun `constructs the legacy path never applies are unmapped, not agreement`() {
        val tiered = ShadowFixtures.SAVINGS_CZK.replace(
            "\"rate\":\"0.0300000000\",\"rateType\":\"FIXED\"",
            "\"rateType\":\"TIERED\",\"tiers\":[" +
                "{\"from\":\"0.0000\",\"rate\":\"0.0200000000\",\"to\":\"10000.0000\"}," +
                "{\"from\":\"10000.0000\",\"rate\":\"0.0300000000\"}]",
        )
        assertThat(comparator.compare(ShadowFixtures.parse(tiered), ShadowFixtures.accrual("250000.00", "20.547950")))
            .containsExactly(InterestShadowResult.Unmapped("tiered-rate"))
        assertThat(
            comparator.compare(ShadowFixtures.parse(), ShadowFixtures.accrual("1.00", "0.000082", currency = "EUR")),
        )
            .containsExactly(InterestShadowResult.Unmapped("currency"))
    }
}
