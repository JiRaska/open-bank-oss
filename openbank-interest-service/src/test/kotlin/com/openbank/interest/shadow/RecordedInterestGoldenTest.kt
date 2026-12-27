// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.shadow

import com.openbank.interest.application.usecase.InterestShadowComparator
import com.openbank.interest.application.usecase.InterestShadowResult
import com.openbank.interest.domain.model.DayCount
import com.openbank.interest.domain.shadow.ShadowLegacyAccrual
import com.openbank.interest.domain.shadow.ShadowLegacyCapitalization
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * ADR-0352 §10: the interest switch needs bit-exact golden tests over accruals and capitalisations that a
 * RUNNING interest-service recorded, not over generated inputs ([InterestShadowParityTest] covers those).
 *
 * `product-ir-recorded/` holds every accrual (2026-06-18 to 2026-12-24) and capitalisation the sandbox
 * service had written by 2026-12-24, as stored, without any account, product, configuration or ledger id;
 * `capitalisation` is a number made for the export that links an accrual to the period that paid it.
 *
 * Its limits: one currency (CZK), one rate (4 %) and one day count (ACT/365). It says nothing about the
 * others, and it does not replace the shadow period of §9.
 */
class RecordedInterestGoldenTest {

    private val comparator = InterestShadowComparator(ProductInterpreter(FinanceProductArithmetic))
    private val accruals = rows("recorded-accruals.csv")
    private val capitalisations = rows("recorded-capitalisations.csv")
    private val recordedRate = ShadowFixtures.withRate("0.0400000000")

    @Test
    fun `the export is complete and holds only the terms the IR under test states`() {
        assertThat(accruals).hasSize(671)
        assertThat(capitalisations).hasSize(14)
        assertThat(accruals.map { Triple(it["annual_rate"], it["day_count"], it["currency"]) }.distinct())
            .containsExactly(Triple("0.04", "ACT_365", "CZK"))
        for (c in capitalisations) {
            val paid = accruals.filter { it["capitalisation"] == c["capitalisation"] }
            assertThat(paid.sumOf { it.amount("accrued_amount") }).isEqualByComparingTo(c.amount("total_accrued"))
        }
    }

    @Test
    fun `the IR reproduces every recorded accrual at scale 6`() {
        assertThat(accrualDivergences(recordedRate)).isEmpty()
    }

    @Test
    fun `the IR reproduces every recorded capitalisation at currency scale`() {
        val revision = ShadowFixtures.parse(recordedRate)
        val results = capitalisations.flatMap { c ->
            comparator.compare(
                revision,
                ShadowLegacyCapitalization(
                    ID, ID, "recorded", c.getValue("currency"), "r", null, LocalDate.parse(c.getValue("period_to")),
                    c.amount("total_accrued"), c.amount("gross_amount"), c.amount("tax_amount"),
                ),
            )
        }
        assertThat(results).hasSize(capitalisations.size).allSatisfy {
            assertThat(it).isInstanceOf(InterestShadowResult.Compared::class.java)
            assertThat((it as InterestShadowResult.Compared).diverged).describedAs("$it").isFalse()
        }
    }

    @Test
    fun `today's service arithmetic still produces the recorded daily rates`() {
        for (a in accruals) {
            val date = LocalDate.parse(a.getValue("accrual_date"))
            val rate = DayCount.valueOf(a.getValue("day_count")).dailyRate(a.amount("annual_rate"), date)
            assertThat(rate).describedAs("$a").isEqualByComparingTo(a.amount("daily_rate"))
        }
    }

    @Test
    fun `the comparison can fail - a rate one basis point higher diverges on every recorded accrual`() {
        assertThat(accrualDivergences(ShadowFixtures.withRate("0.0401000000"))).hasSize(accruals.size)
    }

    private fun accrualDivergences(ir: String): List<String> {
        val revision = ShadowFixtures.parse(ir)
        return accruals.mapNotNull { a ->
            val legacy = ShadowLegacyAccrual(
                ID, ID, "recorded", a.getValue("currency"), "r", null, LocalDate.parse(a.getValue("accrual_date")),
                a.amount("balance"), a.amount("accrued_amount"), decidedByPin = true,
            )
            val result = comparator.compare(revision, legacy).single()
            "$a: $result".takeIf { result !is InterestShadowResult.Compared || result.diverged }
        }
    }

    private fun Map<String, String>.amount(column: String): BigDecimal = getValue(column).toBigDecimal()

    private fun rows(name: String): List<Map<String, String>> {
        val lines = checkNotNull(javaClass.getResourceAsStream("/product-ir-recorded/$name")) { name }
            .bufferedReader().readLines().filter { it.isNotBlank() }
        val header = lines.first().split(',')
        return lines.drop(1).map { header.zip(it.split(',')).toMap() }
    }

    private companion object {
        private val ID = UUID(0, 0)
    }
}
