// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.finance.deposit

import com.openbank.libs.domain.money.RoundingPolicy
import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.WaiveOperator
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.BalanceSample
import com.openbank.libs.product.ir.BonusRate
import com.openbank.libs.product.ir.CapitalisationRounding
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.FinalResidue
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.HookRule
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.IrDayCount
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductClock
import com.openbank.libs.product.ir.ProductEvent
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductMonotonicity
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import com.openbank.libs.product.ir.ProductStateTransition
import com.openbank.libs.product.ir.RateType
import com.openbank.libs.product.ir.Tier
import com.openbank.libs.product.ir.Window
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.flatMap
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.shuffle
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * IR v2 monotonicity (#14210), on the PRODUCTION arithmetic ([FinanceProductArithmetic]) — real day
 * counts, so the generated day matters (leap years under ACT/ACT, 30/360 month ends).
 *
 * Generated v2 revisions vary the rate type (tiers in any rate order), the bonus gate, the accrual
 * rounding policy, the day count, the capitalisation rounding, the final-residue rule, and one
 * scheduled evaluation that runs CAPITALISE / CHARGE_FEE / ACCRUE in any order, each optionally gated,
 * with a fee of any amount, a non-zero floor and an optional waiver. Gates are trees of `and` / `or` /
 * `not` over `BALANCE` comparisons (all six operators) and `balanceMin`. Balance pairs include the
 * thresholds' own edges (t − 0.01, t, t + 0.01), where a gate flips.
 */
class ProductIrV2MonotonicityPropertyTest {

    private val interpreter = ProductInterpreter(FinanceProductArithmetic)
    private val config = PropTestConfig(seed = 14210L, iterations = 4000)
    private val run = ProductEvent(Hook.SCHEDULED, tag = "RUN")
    private val epoch = LocalDate.of(2023, 1, 1)

    private fun cents(n: Long) = BigDecimal.valueOf(n, 2)
    private fun rate(bp: Int) = BigDecimal.valueOf(bp.toLong(), 4)

    private val base: ProductRevisionIr = ProductIrParser.parse(
        """
        { "irVersion": 2, "productCode": "MONO", "currency": "EUR",
          "interest": { "ruleId": "interest.base", "rateType": "FIXED", "rate": "0.02",
                        "dayCount": "ACT_365_FIXED", "accrualCadence": "DAILY",
                        "capitalisationCadence": "MONTHLY", "accrualRounding": "INTEREST_ACCRUAL",
                        "postingRounding": "LEDGER_POSTING" },
          "fees": [ { "ruleId": "fee.f", "feeCode": "F", "amount": "5.00", "cadence": "MONTHLY",
                      "accountingClass": "FEE_INCOME", "floor": "10.00" } ],
          "hooks": {
            "onOpen": [ { "ruleId": "open.run",
              "action": { "type": "SCHEDULE", "hook": "scheduled", "tag": "RUN", "cadence": "DAILY" } } ],
            "scheduled": [ { "ruleId": "run.accrue", "trigger": "RUN", "action": { "type": "ACCRUE_INTEREST" } } ],
            "onClose": [ { "ruleId": "close.capitalise", "action": { "type": "CAPITALISE_INTEREST" } } ] } }
        """.trimIndent(),
    )

    private val threshold = Arb.long(0L..2_000_000L).map(::cents)

    private val leaf: Arb<Predicate> = Arb.choice(
        Arb.bind(threshold, Arb.element(WaiveOperator.entries)) { t, op ->
            Predicate.Comparison(WaiveAttribute.BALANCE, op, t)
        },
        Arb.bind(threshold, Arb.element(WaiveOperator.entries)) { t, op -> Predicate.BalanceMin(Window(30), op, t) },
    )

    private val gate: Arb<Predicate> = Arb.choice(
        leaf,
        leaf.map { Predicate.Not(it) },
        Arb.list(leaf, 2..2).map { Predicate.And(it) },
        Arb.list(leaf, 2..2).map { Predicate.Or(it) },
        Arb.list(leaf, 2..2).map { Predicate.Not(Predicate.Or(it)) },
    )

    private val accrualPolicies = RoundingPolicy.entries.filter { it.fixedScale != null }

    private val interest = Arb.bind(
        Arb.list(Arb.int(0..800), 1..4),
        Arb.list(Arb.long(1L..500_000L), 3..3),
        Arb.element(RateType.FIXED, RateType.TIERED),
        gate.orNull(0.3),
        Arb.int(0..300),
        Arb.element(accrualPolicies),
        Arb.element(IrDayCount.entries),
    ) { rates, widths, rateType, bonusGate, bonusBp, policy, dayCount ->
        var from = BigDecimal.ZERO
        val tiers = rates.mapIndexed { i, r ->
            val to = if (i == rates.lastIndex) null else from + cents(widths[i])
            Tier(from, to, rate(r)).also { if (to != null) from = to }
        }
        val t = base.interest!!.copy(accrualRounding = policy, dayCount = dayCount)
        val withRate = if (rateType == RateType.TIERED) {
            t.copy(rateType = RateType.TIERED, rate = null, tiers = tiers)
        } else {
            t.copy(rate = rate(rates.first()))
        }
        withRate.copy(bonus = bonusGate?.let { BonusRate("interest.bonus", rate(bonusBp), it) })
    }

    /** One scheduled evaluation: ACCRUE always, CAPITALISE and CHARGE_FEE optionally, any order, any gates. */
    private val runRules = Arb.bind(
        Arb.boolean(),
        Arb.boolean(),
        gate.orNull(0.6),
        gate.orNull(0.6),
        gate.orNull(0.6),
    ) { cap, fee, capGate, feeGate, accrueGate ->
        buildList {
            add(HookRule("run.accrue", "RUN", accrueGate, Action.AccrueInterest))
            if (cap) add(HookRule("run.capitalise", "RUN", capGate, Action.CapitaliseInterest))
            if (fee) add(HookRule("run.fee", "RUN", feeGate, Action.ChargeFee("fee.f")))
        }
    }.flatMap { Arb.shuffle(it) }

    /** One prePosting evaluation: ACCRUE always, an optionally gated REJECT optionally, any order. */
    private val preRules = Arb.bind(Arb.boolean(), gate.orNull(0.2), gate.orNull(0.6)) { reject, rejectGate, accGate ->
        buildList {
            add(HookRule("pre.accrue", null, accGate, Action.AccrueInterest))
            if (reject) add(HookRule("pre.reject", null, rejectGate, Action.Reject("LIMIT")))
        }
    }.flatMap { Arb.shuffle(it) }

    /** The generated evaluation runs on `scheduled` RUN, or on `prePosting` where `Reject` is legal. */
    private val evaluations = Arb.choice(
        runRules.map { Hook.SCHEDULED to it },
        preRules.map { Hook.PRE_POSTING to it },
    )

    private val revisions: Arb<ProductRevisionIr> = Arb.bind(
        interest,
        evaluations,
        Arb.element(CapitalisationRounding.entries),
        Arb.element(FinalResidue.entries),
        Arb.long(1L..50_000L),
        Arb.long(0L..200_000L),
        gate.orNull(0.4),
    ) { terms, (hook, rules), capRounding, residue, feeAmount, floor, waiver ->
        base.copy(
            interest = terms.copy(capitalisationRounding = capRounding, finalResidue = residue),
            fees = base.fees.map { it.copy(amount = cents(feeAmount), floor = cents(floor), waiver = waiver) },
            hooks = base.hooks + (hook to rules),
        )
    }

    private fun thresholds(p: Predicate?): List<BigDecimal> = when (p) {
        null -> emptyList()
        is Predicate.Comparison -> listOfNotNull(p.threshold as? BigDecimal)
        is Predicate.BalanceMin -> listOf(p.amount)
        is Predicate.And -> p.operands.flatMap(::thresholds)
        is Predicate.Or -> p.operands.flatMap(::thresholds)
        is Predicate.Not -> thresholds(p.operand)
        else -> emptyList()
    }

    private fun thresholds(rev: ProductRevisionIr): List<BigDecimal> {
        val gates = listOf(rev.interest?.bonus?.predicate) + rev.fees.map { it.waiver } +
            rev.hooks.values.flatten().map { it.whenPredicate }
        return gates.flatMap(::thresholds)
    }

    private val oneCent = BigDecimal("0.01")

    /** A revision with a balance pair: random, or straddling / sitting on one of its own thresholds. */
    private val cases = revisions.flatMap { rev ->
        val ts = thresholds(rev)
        val random = Arb.bind(Arb.long(-200_000L..2_000_000L), Arb.long(-200_000L..2_000_000L)) { a, b ->
            cents(minOf(a, b)) to cents(maxOf(a, b))
        }
        val pairs = if (ts.isEmpty()) {
            random
        } else {
            Arb.choice(
                random,
                Arb.element(ts).map { it - oneCent to it },
                Arb.element(ts).map { it to it + oneCent },
                Arb.element(ts).map { it to it },
            )
        }
        Arb.bind(pairs, Arb.int(0..3650), Arb.long(0L..5_000_000L)) { pair, day, accrued ->
            Case(rev, pair.first, pair.second, epoch.plusDays(day.toLong()), BigDecimal.valueOf(accrued, 6))
        }
    }

    private data class Case(
        val rev: ProductRevisionIr,
        val lo: BigDecimal,
        val hi: BigDecimal,
        val today: LocalDate,
        val accrued: BigDecimal,
    )

    private fun state(balance: BigDecimal, accrued: BigDecimal, today: LocalDate) = ProductState(
        currency = "EUR",
        balance = balance,
        accruedInterest = accrued,
        openedOn = today.minusMonths(6),
        balanceSamples = listOf(BalanceSample(today, balance)),
    )

    private fun clock(today: LocalDate) = ProductClock(today.atTime(10, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private val pre = ProductEvent(
        Hook.PRE_POSTING,
        posting = Posting(EventKind.DEPOSIT, PostingDirection.CREDIT, BigDecimal("1.00")),
    )

    private fun eventFor(rev: ProductRevisionIr) =
        if (rev.hooks[Hook.PRE_POSTING].orEmpty().any { it.action == Action.AccrueInterest }) pre else run

    private fun accrual(c: Case, balance: BigDecimal): BigDecimal =
        interpreter.evaluate(c.rev, state(balance, c.accrued, c.today), eventFor(c.rev), clock(c.today))
            .filterIsInstance<Instruction.Post>()
            .filter { it.narrative.endsWith("interest accrual") }
            .fold(BigDecimal.ZERO) { acc, p -> acc + p.lines.first().amount }

    private fun falls(c: Case) = accrual(c, c.lo) > accrual(c, c.hi)

    @Test
    fun `a v2 revision ProductMonotonicity passes never accrues less on a higher balance`(): Unit = runBlocking {
        var checked = 0
        checkAll(config, cases) { c ->
            assertThat(c.rev.irVersion).isEqualTo(2)
            if (ProductMonotonicity.isMonotone(c.rev)) {
                checked++
                assertThat(falls(c)).describedAs("${c.lo} -> ${c.hi} on ${c.today}: ${c.rev}").isFalse()
            }
        }
        assertThat(checked).describedAs("monotone revisions generated").isGreaterThan(200)
    }

    @Test
    fun `the same generator finds falling v2 revisions, and every one is flagged`(): Unit = runBlocking {
        var violations = 0
        checkAll(config, cases) { c ->
            if (falls(c)) {
                violations++
                assertThat(ProductMonotonicity.findings(c.rev)).describedAs("${c.lo} -> ${c.hi}: ${c.rev}").isNotEmpty()
            }
        }
        assertThat(violations).describedAs("counterexamples found").isGreaterThan(10)
    }

    @Test
    fun `capitalisation is non-decreasing, DOWN never over-posts, a final write-off zeroes accrued`(): Unit =
        runBlocking {
            val accruedPairs = Arb.bind(Arb.long(-1_000_000L..1_000_000_000L), Arb.long(-1_000_000L..1_000_000_000L)) {
                    a,
                    b,
                ->
                BigDecimal.valueOf(minOf(a, b), 6) to BigDecimal.valueOf(maxOf(a, b), 6)
            }
            val cap = listOf(HookRule("run.cap", "RUN", null, Action.CapitaliseInterest))
            checkAll(
                config.copy(iterations = 2000),
                accruedPairs,
                Arb.element(CapitalisationRounding.entries),
                Arb.element(FinalResidue.entries),
                Arb.element("EUR", "JPY", "BHD"),
            ) { (lo, hi), mode, residue, ccy ->
                val rev = base.copy(
                    currency = ccy,
                    interest = base.interest!!.copy(capitalisationRounding = mode, finalResidue = residue),
                    hooks = base.hooks + (Hook.SCHEDULED to cap),
                )
                val today = epoch
                fun stateOf(a: BigDecimal) = state(BigDecimal("100.00"), a, today).copy(currency = ccy)
                fun posted(a: BigDecimal) = interpreter.evaluate(rev, stateOf(a), run, clock(today))
                    .filterIsInstance<Instruction.Post>()
                    .firstOrNull { it.narrative == "interest capitalisation" }?.lines?.first()?.amount
                    ?: BigDecimal.ZERO
                assertThat(posted(lo)).isLessThanOrEqualTo(posted(hi))
                if (mode == CapitalisationRounding.DOWN) {
                    val unit = BigDecimal.ONE.movePointLeft(java.util.Currency.getInstance(ccy).defaultFractionDigits)
                    assertThat(posted(hi)).isLessThanOrEqualTo(hi.max(BigDecimal.ZERO))
                    if (hi.signum() > 0) assertThat(hi - posted(hi)).isLessThan(unit)
                }
                val closing = stateOf(hi)
                val out = interpreter.evaluate(rev, closing, ProductEvent(Hook.ON_CLOSE), clock(today))
                val after = ProductStateTransition.apply(closing, out, today).accruedInterest
                if (residue == FinalResidue.WRITE_OFF) assertThat(after.signum()).isZero()
            }
        }

    @Test
    fun `without a waiver a floored fee leaves a non-decreasing balance, never below min(balance, floor)`(): Unit =
        runBlocking {
            val pairs = Arb.bind(Arb.long(-100_000L..500_000L), Arb.long(-100_000L..500_000L)) { a, b ->
                cents(minOf(a, b)) to cents(maxOf(a, b))
            }
            val fee = listOf(HookRule("run.fee", "RUN", null, Action.ChargeFee("fee.f")))
            checkAll(
                config.copy(iterations = 2000),
                pairs,
                Arb.long(1L..50_000L),
                Arb.long(0L..200_000L),
            ) { (lo, hi), amount, floorCents ->
                val floor = cents(floorCents)
                val rev = base.copy(
                    fees = base.fees.map { it.copy(amount = cents(amount), floor = floor, waiver = null) },
                    hooks = base.hooks + (Hook.SCHEDULED to fee),
                )
                fun after(b: BigDecimal): BigDecimal {
                    val s = state(b, BigDecimal.ZERO, epoch)
                    val out = interpreter.evaluate(rev, s, run, clock(epoch))
                    return ProductStateTransition.apply(s, out, epoch).balance
                }
                assertThat(after(lo)).isLessThanOrEqualTo(after(hi))
                assertThat(after(hi)).isGreaterThanOrEqualTo(hi.min(floor))
            }
        }
}
