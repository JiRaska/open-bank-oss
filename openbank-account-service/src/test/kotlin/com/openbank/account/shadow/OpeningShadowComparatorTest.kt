// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.usecase.OpeningShadowComparator
import com.openbank.account.application.usecase.OpeningShadowResult
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.WaiveOperator
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.HookRule
import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.Window
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * The onOpen mapping (ADR-0352 §9). Negative cases first: an IR that would refuse an opening the legacy
 * path allowed must read as divergence, and a rule the opening state cannot decide must never read as
 * agreement.
 */
class OpeningShadowComparatorTest {

    private val comparator = OpeningShadowComparator(ProductInterpreter(FinanceProductArithmetic))
    private val reference = ShadowFixtures.parse()

    /** IR v1's parser admits REJECT on prePosting only, so an onOpen reject is built in memory. */
    private fun withOnOpen(vararg rules: HookRule): ProductRevisionIr =
        reference.copy(hooks = reference.hooks + (Hook.ON_OPEN to rules.toList()))

    @Test
    fun `an IR reject against a legacy allow diverges on the rejecting rule only`() {
        val ir = withOnOpen(
            HookRule("open.welcome", null, null, Action.Notify("welcome", emptyMap())),
            HookRule("open.kyc-gate", null, null, Action.Reject("KYC_INCOMPLETE")),
            HookRule("open.never-runs", null, null, Action.Notify("later", emptyMap())),
        )
        val results = comparator.compare(ir, ShadowFixtures.opening())
        assertThat(results).containsExactly(
            OpeningShadowResult.Compared("open.welcome", diverged = false),
            OpeningShadowResult.Compared("open.kyc-gate", diverged = true, reasonCode = "KYC_INCOMPLETE"),
        )
    }

    @Test
    fun `a rule gated on a customer attribute the opening state lacks is unmapped, never compared`() {
        val segment = Predicate.Comparison(WaiveAttribute.SEGMENT, WaiveOperator.EQ, textValue = "STUDENT")
        val posting = Predicate.Not(
            Predicate.Comparison(WaiveAttribute.MONTHLY_TURNOVER, WaiveOperator.GT, threshold = BigDecimal.TEN),
        )
        val ir = withOnOpen(
            HookRule("open.student", null, segment, Action.Reject("STUDENT_ONLY")),
            HookRule("open.turnover", null, posting, Action.Notify("x", emptyMap())),
        )
        assertThat(comparator.compare(ir, ShadowFixtures.opening())).containsExactly(
            OpeningShadowResult.Unmapped("predicate:open.student"),
            OpeningShadowResult.Unmapped("predicate:open.turnover"),
        )
    }

    @Test
    fun `another currency than the account's is unmapped`() {
        assertThat(comparator.compare(reference, ShadowFixtures.opening(currency = "CZK")))
            .containsExactly(OpeningShadowResult.Unmapped("currency"))
    }

    @Test
    fun `an empty onOpen hook compares nothing`() {
        assertThat(comparator.compare(withOnOpen(), ShadowFixtures.opening())).isEmpty()
    }

    @Test
    fun `an event-history gate is decidable at opening and does not hide agreement`() {
        val noDeposits = Predicate.NoEvents(EventKind.DEPOSIT, Window(30))
        val ir = withOnOpen(HookRule("open.first", null, noDeposits, Action.Notify("first", emptyMap())))
        assertThat(comparator.compare(ir, ShadowFixtures.opening()))
            .containsExactly(OpeningShadowResult.Compared("open.first", diverged = false))
    }

    @Test
    fun `the reference current account allows the opening - every onOpen rule agrees`() {
        assertThat(comparator.compare(reference, ShadowFixtures.opening())).containsExactly(
            OpeningShadowResult.Compared("open.schedule-fee", diverged = false),
            OpeningShadowResult.Compared("open.welcome", diverged = false),
        )
    }
}
