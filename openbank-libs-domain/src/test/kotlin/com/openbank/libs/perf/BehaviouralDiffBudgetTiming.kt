// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.perf

import com.openbank.libs.product.ir.IrFixtures
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.toolkit.BehaviouralDiffInput
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * The measurement behind `BehaviouralDiffInput.MAX_ACCOUNT_DAYS`: one savings revision against a
 * repriced one, over a year, at the cap. Off by default (it measures the
 * machine it runs on); reproduce with
 * `OPENBANK_PERF=1 ./gradlew :openbank-libs-domain:test --tests '*BehaviouralDiffBudgetTiming*'`
 * and read the `TIMING` lines in the test's stderr. Lives outside `com.openbank.libs.product` because
 * it reads the clock, which the interpreter's purity rule forbids there.
 */
@EnabledIfEnvironmentVariable(named = "OPENBANK_PERF", matches = "1")
class BehaviouralDiffBudgetTiming {

    private fun document(accounts: Int): String {
        val rows = (0 until accounts).joinToString(",") {
            "{\"id\":\"x$it\",\"initialState\":{\"currency\":\"EUR\",\"balance\":\"${1000 + it}.00\"," +
                "\"openedOn\":\"2026-01-01\"},\"postings\":[{\"on\":\"2026-03-01\",\"kind\":\"DEPOSIT\"," +
                "\"direction\":\"CREDIT\",\"amount\":\"10.00\"}]}"
        }
        return "{\"range\":{\"from\":\"2026-01-01\",\"to\":\"2026-12-31\",\"zone\":\"UTC\"},\"accounts\":[$rows]}"
    }

    @Test
    fun `a diff at the account-day cap finishes within seconds`() {
        val a = IrFixtures.savings()
        val repriced = IrFixtures.savingsJson.replace("\"0.0250\"", "\"0.0350\"")
        assertThat(repriced).isNotEqualTo(IrFixtures.savingsJson)
        val b = ProductIrParser.parse(repriced)
        // 547 x 365 = 199 655 account-days: the largest whole-account portfolio under the cap.
        val atCap = document(547)
        BehaviouralDiffInput.run(a, b, atCap, IrFixtures.StubArithmetic) // warm-up
        val millis = (1..3).map {
            val t0 = System.nanoTime()
            val r = BehaviouralDiffInput.run(a, b, atCap, IrFixtures.StubArithmetic)
            assertThat(r.ok).isTrue()
            (System.nanoTime() - t0) / 1_000_000
        }
        System.err.println("TIMING accountDays=199655 runsMs=$millis")
        // A printed measurement with a coarse guard: about twice the slowest run observed (2.7 s), so a
        // regression of that order fails while machine noise does not.
        assertThat(millis.min()).isLessThan(5_000)
    }
}
