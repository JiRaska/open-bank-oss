// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.simulation.scenario

import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayRange
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.testing.product.PortfolioShape
import com.openbank.libs.testing.product.SyntheticPortfolio
import com.openbank.simulation.model.CapitalisationResidueTracker
import com.openbank.simulation.model.ProductShadowBook
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/**
 * ADR-0352 phase 4: every reference product, loaded signed, replayed over a generated portfolio for
 * three simulated years (2027–2029, so a leap year and 36 month ends), with the shadow ledger
 * proving a zero trial balance at every day end. Two-sided like every scenario here: the harness
 * also finds a book that loses a line, and refuses a revision whose signature does not verify.
 */
class ProductReplayScenarioTest {

    private val range = ReplayRange(LocalDate.of(2027, 1, 1), LocalDate.of(2029, 12, 31), ZoneId.of("Europe/Prague"))

    private fun portfolio(case: ProductReplayScenario.ReferenceCase, seed: Long, size: Int): ReplayPortfolio {
        val rev = ProductReplayScenario.loadSigned(case.name)
        return SyntheticPortfolio.generate(
            seed,
            size,
            PortfolioShape(
                rev.currency,
                range.from,
                range.to,
                thresholds(rev),
                overdraftAllowed = case.overdraftFloor.signum() < 0,
            ),
        )
    }

    @Test
    fun `every reference product replays three years with all invariants holding`() {
        for (case in ProductReplayScenario.CASES) {
            val report = ProductReplayScenario.run(case, portfolio(case, 20_270_101L, 200), range)
            val (known, unexpected) = report.violations.partition { it.substringBefore(':') in case.knownViolations }
            assertThat(unexpected).describedAs(case.name).isEmpty()
            assertThat(
                known.map {
                    it.substringBefore(':')
                }.toSet(),
            ).describedAs(case.name).isEqualTo(case.knownViolations)
            assertThat(report.daysChecked).isEqualTo(range.days.toInt())
            assertThat(report.result.evaluations).isPositive().isLessThanOrEqualTo(report.evaluationBound)
            assertThat(report.result.accounts.sumOf { it.counts.values.sum() }).describedAs(case.name).isPositive()
            // Only the product's own debits may take a balance below the floor: the monthly fee draining
            // a dormant account under its waiver threshold, and the term deposit's early-withdrawal
            // penalty on an account its known overdraw already took below zero.
            assertThat(report.findings.flatMap { it.rules }.toSet()).describedAs(case.name)
                .isSubsetOf("scheduled.fee", "posting.early-withdrawal")
        }
    }

    @Test
    fun `a dormant savings account under the waiver threshold is drained below zero by the fee alone`() {
        val case = ProductReplayScenario.CASES.first { it.name == "savings-fixed" }
        val report = ProductReplayScenario.run(case, portfolio(case, 20_270_101L, 200), range)
        assertThat(report.findings).isNotEmpty.allMatch {
            it.minBalance.signum() < 0 &&
                it.rules == listOf("scheduled.fee")
        }
    }

    @Test
    fun `the same seed reproduces the same replay`() {
        val case = ProductReplayScenario.CASES.first()
        val a = ProductReplayScenario.run(case, portfolio(case, 99L, 50), range).result
        val b = ProductReplayScenario.run(case, portfolio(case, 99L, 50), range).result
        assertThat(b.accounts).isEqualTo(a.accounts)
        assertThat(b.conservation).isEqualTo(a.conservation)
    }

    @Test
    fun `a shadow book that loses a line is caught at the first day end it unbalances`() {
        val case = ProductReplayScenario.CASES.first()
        val report = ProductReplayScenario.run(
            case,
            portfolio(case, 7L, 20),
            range,
            ProductShadowBook(dropLineEvery = 97),
        )
        assertThat(report.violations).anyMatch { it.startsWith("shadow-trial-balance:") }
        assertThat(report.violations).anyMatch { it.startsWith("shadow-deposit-reconciles:") }
    }

    @Test
    fun `a revision whose signature does not verify is refused before it is replayed`() {
        val otherKey = HmacIrSigner("a-different-simulation-signing-key".toByteArray(), "simulation-hmac-1")
        assertThatThrownBy { ProductReplayScenario.loadSigned("savings-fixed", otherKey) }
            .isInstanceOf(PinnedRevisionUnavailableException::class.java)
    }

    @Test
    fun `an overdraft floor tighter than the product's is reported`() {
        val case = ProductReplayScenario.CASES.first { it.name == "current-account" }
        val strict = case.copy(overdraftFloor = BigDecimal.ZERO)
        val report = ProductReplayScenario.run(strict, portfolio(case, 5L, 200), range)
        assertThat(report.violations).anyMatch { it.startsWith("no-negative-balance:") }
        assertThat(ProductReplayScenario.run(case, portfolio(case, 5L, 200), range).violations).isEmpty()
    }

    companion object {
        /** Every balance the revision changes behaviour at: tier edges, waiver and bonus thresholds. */
        fun thresholds(rev: ProductRevisionIr): List<BigDecimal> {
            fun walk(p: Predicate?): List<BigDecimal> = when (p) {
                null -> emptyList()
                is Predicate.Comparison -> listOfNotNull(p.threshold)
                is Predicate.BalanceMin -> listOf(p.amount)
                is Predicate.And -> p.operands.flatMap { walk(it) }
                is Predicate.Or -> p.operands.flatMap { walk(it) }
                is Predicate.Not -> walk(p.operand)
                else -> emptyList()
            }
            val tiers = rev.interest?.tiers.orEmpty().flatMap { listOfNotNull(it.from, it.to) }
            return (tiers + walk(rev.interest?.bonus?.predicate) + rev.fees.flatMap { walk(it.waiver) })
                .filter { it.signum() > 0 }.distinct().sorted()
        }
    }

    @Test
    fun `accrued interest closes against capitalisations for a periodic and an at-maturity product`() {
        for (name in listOf("savings-fixed", "term-deposit")) {
            val case = ProductReplayScenario.CASES.first { it.name == name }
            val report = ProductReplayScenario.run(case, portfolio(case, 20_270_101L, 200), range)
            val capitalised = report.closures.values.filter { it.residues.isNotEmpty() }
            assertThat(capitalised).describedAs(name).isNotEmpty
            for (c in capitalised) {
                // Closure: what accrued, less what was capitalised and otherwise debited, is what is left.
                assertThat(c.implied).describedAs(name)
                    .isEqualByComparingTo(c.opening + c.accrued - c.capitalised - c.otherDebits)
                // IR v1 limitation: HALF_UP leaves at most half a cent per capitalisation, not zero.
                assertThat(c.residues).describedAs(name).allSatisfy {
                    assertThat(it.abs()).isLessThanOrEqualTo(CapitalisationResidueTracker.V1_RESIDUE_BOUND)
                }
            }
            // term-deposit also accrues past maturity with nothing to capitalise it (#18762).
            val expected = setOfNotNull(
                ProductReplayScenario.V1_CAPITALISATION_RESIDUE,
                ProductReplayScenario.ACCRUAL_AFTER_FINAL_CAPITALISATION.takeIf { name == "term-deposit" },
            )
            assertThat(report.limitations).describedAs(name).isEqualTo(expected)
            assertThat(
                report.violations.filter {
                    it.startsWith("accrued-closure") || it.startsWith("capitalisation-")
                },
            )
                .describedAs(name).isEmpty()
        }
    }

    @Test
    fun `the HALF_UP remainder carries across monthly capitalisations instead of accumulating`() {
        val case = ProductReplayScenario.CASES.first { it.name == "savings-fixed" }
        val report = ProductReplayScenario.run(case, portfolio(case, 20_270_101L, 200), range)
        val multi = report.closures.values.filter { it.residues.size >= 12 }
        assertThat(multi).isNotEmpty
        // Each residue is the carried remainder after that capitalisation, so it stays inside one
        // capitalisation's bound however many there were; an accumulating error would exceed it.
        assertThat(multi.flatMap { it.residues }).allSatisfy {
            assertThat(it.abs()).isLessThanOrEqualTo(CapitalisationResidueTracker.V1_RESIDUE_BOUND)
        }
        // And it is a real limitation, not a vacuous pass: some capitalisation rounded the cent up.
        assertThat(multi.flatMap { it.residues }).anyMatch { it.signum() < 0 }
    }

    private fun v2Report(name: String): ProductReplayReport {
        val case = ProductReplayScenario.CASES.first { it.name == name }
        return ProductReplayScenario.run(case, portfolio(case, 20_270_101L, 200), range)
    }

    @Test
    fun `IR v2 write-off closes every final capitalisation at exactly zero, for capitalise and pay-out`() {
        for (d in listOf(
            ProductReplayScenario.V2_TERM_DEPOSIT_CAPITALISE_WRITE_OFF,
            ProductReplayScenario.V2_TERM_DEPOSIT_PAY_OUT_WRITE_OFF,
        )) {
            val report = v2Report(d.name)
            val finals = report.closures.values.flatMap { it.finalResidues }
            // Not vacuous: maturities happened inside the range.
            assertThat(finals).describedAs(d.name).isNotEmpty
            // Exact, not bounded: compareTo, no tolerance.
            assertThat(finals).describedAs(d.name).allSatisfy { assertThat(it).isEqualByComparingTo(BigDecimal.ZERO) }
            assertThat(report.violations).describedAs(d.name).isEmpty()
            // v2 no longer reports a residue limitation; the only one left is post-maturity accrual (#18762):
            // after a pay-out, later customer deposits accrue again on the reopened balance.
            assertThat(report.limitations).describedAs(d.name)
                .containsExactly(ProductReplayScenario.ACCRUAL_AFTER_FINAL_CAPITALISATION)
        }
    }

    /**
     * Pins a known gap rather than hiding it (#18762, an open product decision): a CAPITALISE term
     * deposit keeps its daily accrual schedule after maturity, so the position accrues again after the
     * exact-zero final capitalisation and nothing capitalises it later. The report names it.
     */
    @Test
    fun `exact zero is a property of the final capitalisation, not of the replay's last day`() {
        val report = v2Report(ProductReplayScenario.V2_TERM_DEPOSIT_CAPITALISE_WRITE_OFF.name)
        val matured = report.closures.values.filter { it.finalResidues.isNotEmpty() }
        assertThat(matured).isNotEmpty.anyMatch { it.accruedAfterFinal.signum() > 0 && it.implied.signum() > 0 }
        assertThat(report.limitations).contains(ProductReplayScenario.ACCRUAL_AFTER_FINAL_CAPITALISATION)
    }

    @Test
    fun `the carried-residue bound follows postingRounding, not capitalisationRounding alone`() {
        val report = v2Report(ProductReplayScenario.V2_TERM_DEPOSIT_HALF_UP_WHOLE_UNIT_CARRY.name)
        val residues = report.closures.values.flatMap { it.residues }
        // TAX_WITHHOLDING is scale 0, DOWN: residues up to a whole euro, which a flat half-cent bound
        // keyed on capitalisationRounding = HALF_UP would have reported as a violation.
        assertThat(residues).anyMatch { it > CapitalisationResidueTracker.V1_RESIDUE_BOUND }
        assertThat(residues).allSatisfy {
            assertThat(it).isGreaterThanOrEqualTo(BigDecimal.ZERO).isLessThan(BigDecimal.ONE)
        }
        assertThat(report.violations).isEmpty()
        // The bound still bites: a residue of a whole unit is outside it.
        assertThat(CapitalisationResidueTracker.withinRoundingBound(BigDecimal.ONE, java.math.RoundingMode.DOWN, 0))
            .isFalse()
    }

    @Test
    fun `the write-off is doing work - the same portfolio under CARRY leaves a non-zero final residue`() {
        val carry = v2Report(ProductReplayScenario.V2_TERM_DEPOSIT_CAPITALISE_CARRY.name)
        val finals = carry.closures.values.flatMap { it.finalResidues }
        assertThat(finals).isNotEmpty.anyMatch { it.signum() != 0 }
        // CARRY is legitimately not exact: DOWN keeps 0 <= r < 0.01, named as a v2 limitation, no violation.
        assertThat(finals).allSatisfy {
            assertThat(it).isGreaterThanOrEqualTo(BigDecimal.ZERO)
                .isLessThan(CapitalisationResidueTracker.V2_DOWN_RESIDUE_LIMIT)
        }
        assertThat(carry.violations).isEmpty()
        assertThat(carry.limitations).containsExactlyInAnyOrder(
            ProductReplayScenario.V2_CAPITALISATION_RESIDUE_CARRIED,
            ProductReplayScenario.ACCRUAL_AFTER_FINAL_CAPITALISATION,
        )
    }
}
