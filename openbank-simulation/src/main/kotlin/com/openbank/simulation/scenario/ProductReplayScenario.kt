// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.simulation.scenario

import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.product.WaiveOperator
import com.openbank.libs.product.ir.AccountingClass
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.Cadence
import com.openbank.libs.product.ir.CapitalisationRounding
import com.openbank.libs.product.ir.FinalResidue
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.IrDayCount
import com.openbank.libs.product.ir.IrLimits
import com.openbank.libs.product.ir.IrVersion
import com.openbank.libs.product.ir.MaturityAction
import com.openbank.libs.product.ir.PostingAttribute
import com.openbank.libs.product.ir.ProductClock
import com.openbank.libs.product.ir.ProductEvent
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import com.openbank.libs.product.replay.ProductReplay
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayRange
import com.openbank.libs.product.replay.ReplayResult
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.SignedRevisionCopy
import com.openbank.libs.productrevision.SignedRevisionSource
import com.openbank.products.catalog.ReferenceProducts
import com.openbank.products.dsl.ProductDefinition
import com.openbank.products.dsl.postingComparison
import com.openbank.products.dsl.product
import com.openbank.simulation.model.CapitalisationResidueTracker
import com.openbank.simulation.model.ProductShadowBook
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * ADR-0352 phase 4: a published reference product (`openbank-products`) replayed over a portfolio
 * for several simulated years through the one pure interpreter, with every instruction booked into
 * the [ProductShadowBook].
 *
 * The revision is loaded the way a consumer loads it — signed at "publish", then fetched and
 * verified by `PinnedRevisionLoader` against its pin — so the scenario exercises the signed path,
 * not a bare `compile()`. The signing key is a fixed simulation HMAC key: deterministic, and never
 * a deployment key (`HmacIrSigner` is the laptop/test adapter by its own contract).
 *
 * Invariants checked after the run, each a named violation in [ProductReplayReport.violations]:
 *
 * | invariant | meaning |
 * |---|---|
 * | `product-money-conservation` | every `Post` balanced per currency over the run |
 * | `shadow-trial-balance` | the shadow book's trial balance is zero at every simulated day end |
 * | `shadow-deposit-reconciles` | each customer's deposit position equals the replay's final balance |
 * | `no-negative-balance` | no accepted customer posting leaves a balance below the product's overdraft floor |
 * | `monotone-tier` | a larger balance never accrues less interest on the same day |
 * | `bounded-termination` | evaluations within the replay's structural bound |
 * | `accrued-closure-reconciles` | per account, opening + accrued - capitalised - other debits == the book's accrued-interest-payable position |
 * | `capitalisation-residue-bounded` | no capitalisation leaves more than the rounding it posts with allows: half a unit either way (HALF_*), `[0, unit)` (DOWN), at `postingRounding`'s scale, or the currency's under IR v2 `DOWN` |
 * | `final-residue-exact-zero` | IR v2 with `finalResidue: WRITE_OFF` only: every final capitalisation leaves accrued interest payable at exactly 0 |
 *
 * IR v1 capitalises HALF_UP to the cent, so the residue a capitalisation leaves is not zero: it is
 * up to 0.005 either way and negative whenever the cent was rounded up (an over-payment of under
 * half a cent, recovered from the next period's accrual). An `AT_MATURITY` product keeps its last
 * residue on accrued interest payable for good. That is the named limitation
 * [V1_CAPITALISATION_RESIDUE], reported in [ProductReplayReport.limitations] rather than read as a
 * pass; an explicit rounding mode and a final residue sweep are IR v2 work.
 *
 * IR v2 (#14210) closes that gap only where the revision asks it to. With `finalResidue: WRITE_OFF`
 * the FINAL capitalisation writes `accrued - posted` off against interest expense, and the replay
 * asserts the position it leaves is exactly zero — no tolerance. That is scoped deliberately: a v2
 * revision with `finalResidue: CARRY`, and every NON-final capitalisation (monthly, or a `ROLL_OVER`
 * maturity), legitimately keeps its residue — inside the rounding mode's bound, reported as the
 * limitation [V2_CAPITALISATION_RESIDUE_CARRIED] — and a product that never capitalises at close
 * keeps whatever it accrued. `onClose` is a final capitalisation too, but [ProductReplay] never
 * evaluates `onClose` (it replays a calendar, not account closure), so that path is held by the
 * `v2-capitalisation-down-and-final-residue` golden, not here.
 *
 * A balance the product's OWN debits (a scheduled fee, a penalty) take below the floor is not a
 * violation of `prePosting` — no rule of IR v1 can refuse a scheduled fee — and is reported in
 * [ProductReplayReport.findings] with the rules that debited the deposit. On the reference savings
 * product a dormant account below the fee-waiver threshold is drained by the monthly fee and goes
 * negative; the replay surfaces that, it does not hide it.
 *
 * Not part of the seeded per-step `World` loop: a multi-year replay is a different time scale from
 * a 50-step money-path interleaving, so it runs as its own scenario (`ProductReplayScenarioTest`).
 */
object ProductReplayScenario {

    /**
     * A reference product, the floor no accepted customer posting may take its balance below, and
     * the invariants it is KNOWN to violate today. A known violation must still occur — the test
     * fails once it stops — so fixing the product forces the entry out instead of leaving it to rot.
     */
    data class ReferenceCase(
        val name: String,
        val overdraftFloor: BigDecimal,
        val knownViolations: Set<String> = emptySet(),
        /** The definition to replay; null means the published `ReferenceProducts` entry of [name]. */
        val definition: ProductDefinition? = null,
    )

    /** The IR v1 limitation every capitalising product carries: see the class KDoc. */
    const val V1_CAPITALISATION_RESIDUE = "v1-capitalisation-residue"

    /**
     * An IR v2 capitalisation that legitimately carried a residue: any non-final one, or a final one
     * under `finalResidue: CARRY`. Named, so a v2 run that sweeps everything reports no limitation.
     */
    const val V2_CAPITALISATION_RESIDUE_CARRIED = "v2-capitalisation-residue-carried"

    /**
     * An account accrued interest after its final capitalisation, which nothing later capitalises: a
     * term deposit keeps its daily accrual schedule past maturity, after `CAPITALISE` and after a refilled
     * `PAY_OUT` (#18762, open product decision). Reported, not a violation, so the gap is visible in every report rather than hidden.
     */
    const val ACCRUAL_AFTER_FINAL_CAPITALISATION = "accrual-after-final-capitalisation"

    /**
     * IR v2 variants of the reference term deposit, one per final-capitalisation closure path the
     * replay can reach (`MATURE` fires from the calendar; `onClose` never does). Simulation-only: they
     * are not published products, they exist to hold the v2 closure semantics to a multi-year replay.
     */
    val V2_TERM_DEPOSIT_CAPITALISE_WRITE_OFF: ProductDefinition =
        v2TermDeposit("term-deposit-v2-capitalise-write-off", MaturityAction.CAPITALISE, FinalResidue.WRITE_OFF)
    val V2_TERM_DEPOSIT_PAY_OUT_WRITE_OFF: ProductDefinition =
        v2TermDeposit(
            "term-deposit-v2-pay-out-write-off",
            MaturityAction.PAY_OUT,
            FinalResidue.WRITE_OFF,
            CapitalisationRounding.HALF_UP,
        )
    val V2_TERM_DEPOSIT_CAPITALISE_CARRY: ProductDefinition =
        v2TermDeposit("term-deposit-v2-capitalise-carry", MaturityAction.CAPITALISE, FinalResidue.CARRY)

    /** HALF_UP capitalisation posted under a DOWN, whole-unit `postingRounding`: residue `[0, 1)`. */
    val V2_TERM_DEPOSIT_HALF_UP_WHOLE_UNIT_CARRY: ProductDefinition =
        v2TermDeposit(
            "term-deposit-v2-half-up-whole-unit-carry",
            MaturityAction.CAPITALISE,
            FinalResidue.CARRY,
            CapitalisationRounding.HALF_UP,
            postingRounding = "TAX_WITHHOLDING",
        )

    val CASES: List<ReferenceCase> = listOf(
        ReferenceCase("savings-fixed", BigDecimal.ZERO),
        // ReferenceProducts.currentAccount's arranged overdraft: postings may take it to -500.00.
        ReferenceCase("current-account", BigDecimal("-500.00")),
        ReferenceCase("term-deposit", BigDecimal.ZERO),
        v2Case(V2_TERM_DEPOSIT_CAPITALISE_WRITE_OFF),
        v2Case(V2_TERM_DEPOSIT_PAY_OUT_WRITE_OFF),
        v2Case(V2_TERM_DEPOSIT_CAPITALISE_CARRY),
        v2Case(V2_TERM_DEPOSIT_HALF_UP_WHOLE_UNIT_CARRY),
    )

    private fun v2Case(d: ProductDefinition) = ReferenceCase(d.name, BigDecimal.ZERO, definition = d)

    /** The reference term deposit's terms under IR v2, with the closure path chosen by the caller. */
    fun v2TermDeposit(
        name: String,
        maturityAction: MaturityAction,
        finalResidue: FinalResidue,
        rounding: CapitalisationRounding = CapitalisationRounding.DOWN,
        postingRounding: String = "LEDGER_POSTING",
    ): ProductDefinition = product(name, "TERM-DEPOSIT-12M-V2", "EUR", irVersion = IrVersion.V2) {
        interest("interest.base") {
            tier(from = "0.00", to = "10000.00", rate = "0.0200")
            tier(from = "10000.00", to = null, rate = "0.0300")
            dayCount = IrDayCount.ACT_360
            accrualCadence = Cadence.DAILY
            capitalisationCadence = Cadence.AT_MATURITY
            capitalisationRounding = rounding
            this.postingRounding = postingRounding
            this.finalResidue = finalResidue
        }
        termDeposit("term.main", termMonths = 12, maturityAction = maturityAction) {
            penaltyRate("term.early-withdrawal", "0.0100")
        }
        onOpen {
            schedule("open.schedule-accrual", tag = "ACCRUAL", cadence = Cadence.DAILY)
            schedule("open.schedule-maturity", tag = "MATURITY", cadence = Cadence.AT_MATURITY)
        }
        prePosting {
            reject(
                "posting.no-overdraft",
                postingComparison(PostingAttribute.PROJECTED_BALANCE, WaiveOperator.LT, "0.00"),
                reasonCode = "INSUFFICIENT_FUNDS",
            )
            earlyWithdrawalPenalty("posting.early-withdrawal")
        }
        scheduled {
            accrueInterest("scheduled.accrue", trigger = "ACCRUAL")
            mature("scheduled.mature", trigger = "MATURITY")
        }
    }

    /**
     * The rounding mode and scale a capitalisation of [revision] posts with, mirroring
     * `ProductInterpreter.capitalise`: v2 `DOWN` truncates to the currency scale; otherwise the amount
     * is rounded under `interest.postingRounding` (its fixed scale, or the currency's). The carried
     * residue's bound follows from these, not from `capitalisationRounding` alone.
     */
    fun capitalisationRounding(revision: ProductRevisionIr): Pair<RoundingMode, Int> {
        val currency = CurrencyCode.of(revision.currency)
        val currencyScale = currency.defaultFractionDigits
        val terms = revision.interest ?: return RoundingMode.HALF_UP to currencyScale
        if (revision.irVersion >= IrVersion.V2 && terms.capitalisationRounding == CapitalisationRounding.DOWN) {
            return RoundingMode.DOWN to currencyScale
        }
        return terms.postingRounding.mode to terms.postingRounding.scaleFor(currency)
    }

    /**
     * The rules whose evaluation is a FINAL capitalisation under IR v2: `CAPITALISE_INTEREST` on
     * `onClose`, and `MATURE` unless the maturity action is `ROLL_OVER`. Mirrors `ProductInterpreter`.
     */
    fun finalCapitalisationRules(revision: ProductRevisionIr): Set<String> {
        val onClose = revision.hooks[Hook.ON_CLOSE].orEmpty().filter { it.action == Action.CapitaliseInterest }
        val maturing = revision.termDeposit?.takeIf { it.maturityAction != MaturityAction.ROLL_OVER }
            ?.let { revision.hooks.values.flatten().filter { r -> r.action == Action.Mature } }.orEmpty()
        return (onClose + maturing).map { it.ruleId }.toSet()
    }

    private val SIMULATION_SIGNING_SECRET: ByteArray = "openbank-simulation-product-replay-key".toByteArray()
    private const val SIMULATION_KEY_ID = "simulation-hmac-1"

    val interpreter: ProductInterpreter = ProductInterpreter(FinanceProductArithmetic)

    /**
     * Publishes [name] signed and loads it back through the pinned-revision loader. [verifier]
     * defaults to the publishing key; a test passes another to prove the loader refuses.
     */
    fun loadSigned(name: String, verifier: IrSignatureVerifierPort? = null): ProductRevisionIr {
        val definition = requireNotNull(
            CASES.firstOrNull { it.name == name }?.definition ?: ReferenceProducts.byName(name),
        ) { "no reference product $name" }
        val compiled = definition.compile()
        val signer = HmacIrSigner(SIMULATION_SIGNING_SECRET, SIMULATION_KEY_ID)
        val pin = RevisionIdentity(
            productCode = compiled.productCode,
            revisionId = UUID.nameUUIDFromBytes("simulation:$name".toByteArray()),
            revisionNumber = 1,
            irVersion = compiled.irVersion,
            revisionHash = ProductIrCanonical.revisionHash(compiled),
        )
        val copy = SignedRevisionCopy(definition.canonicalJson(), pin, signer.sign(pin))
        val source = SignedRevisionSource { requested -> copy.takeIf { it.identity == requested } }
        return PinnedRevisionLoader(source, verifier ?: signer).load(pin)
    }

    fun run(
        case: ReferenceCase,
        portfolio: ReplayPortfolio,
        range: ReplayRange,
        book: ProductShadowBook = ProductShadowBook(),
    ): ProductReplayReport {
        val revision = loadSigned(case.name)
        book.open(portfolio)
        val residues = CapitalisationResidueTracker(book, finalCapitalisationRules(revision)).also {
            it.open(portfolio)
        }
        val result = ProductReplay(interpreter).run(revision, portfolio, range, residues)
        val violations = ArrayList<String>()
        val findings = ArrayList<ProductDebitBelowFloor>()
        if (!result.conserved) violations += "product-money-conservation: ${result.conservation}"
        book.violations().firstOrNull()?.let { violations += "shadow-trial-balance: $it" }
        for (a in result.accounts) {
            val position = book.deposit(a.id, a.currency)
            if (position.compareTo(a.finalBalance) != 0) {
                violations += "shadow-deposit-reconciles: ${a.id} book $position replay ${a.finalBalance}"
            }
            if (a.minCustomerBalance < case.overdraftFloor) {
                violations +=
                    "no-negative-balance: ${a.id} reached ${a.minCustomerBalance} below ${case.overdraftFloor}"
            }
            if (a.minBalance < case.overdraftFloor) {
                val debiting = a.posted.filter { (k, m) ->
                    k.accountingClass == AccountingClass.CUSTOMER_DEPOSIT && m.debit.signum() > 0
                }.keys.map { it.ruleId }
                findings += ProductDebitBelowFloor(a.id, a.minBalance, debiting)
            }
        }
        val closures = result.accounts.associate { it.id to residues.closure(it.id) }
        violations += closureViolations(revision, result, closures, book)
        val v2 = revision.irVersion >= IrVersion.V2
        val limitations = buildSet {
            if (closures.values.any { c -> c.residues.any { it.signum() != 0 } }) {
                add(if (v2) V2_CAPITALISATION_RESIDUE_CARRIED else V1_CAPITALISATION_RESIDUE)
            }
            if (closures.values.any { it.accruedAfterFinal.signum() > 0 }) add(ACCRUAL_AFTER_FINAL_CAPITALISATION)
        }
        tierViolation(revision, portfolio, range)?.let { violations += "monotone-tier: $it" }
        val bound = evaluationBound(portfolio, range)
        if (result.evaluations > bound) violations += "bounded-termination: ${result.evaluations} > $bound"
        return ProductReplayReport(case, result, book.daysChecked, bound, violations, findings, closures, limitations)
    }

    /** `accrued-closure-reconciles`, `capitalisation-residue-bounded` and `final-residue-exact-zero`, per account. */
    private fun closureViolations(
        revision: ProductRevisionIr,
        result: ReplayResult,
        closures: Map<String, CapitalisationResidueTracker.Closure>,
        book: ProductShadowBook,
    ): List<String> {
        val v2 = revision.irVersion >= IrVersion.V2
        // Exact zero is asserted only where v2 semantics promise it: a final capitalisation that writes
        // off. v1 (frozen HALF_UP), v2 CARRY and every non-final capitalisation keep a bounded residue.
        val exactZero = v2 && revision.interest?.finalResidue == FinalResidue.WRITE_OFF
        val (mode, scale) = capitalisationRounding(revision)
        fun outOfBound(r: BigDecimal): Boolean = !CapitalisationResidueTracker.withinRoundingBound(r, mode, scale)
        return result.accounts.flatMap { a ->
            val c = closures.getValue(a.id)
            val booked = book.accruedPayable(a.id, a.currency)
            listOfNotNull(
                "accrued-closure-reconciles: ${a.id} implied ${c.implied} book $booked"
                    .takeIf { c.implied.compareTo(booked) != 0 },
                c.residues.firstOrNull { outOfBound(it) }
                    ?.let { "capitalisation-residue-bounded: ${a.id} left $it" },
                c.finalResidues.firstOrNull { it.signum() != 0 }?.takeIf { exactZero }
                    ?.let { "final-residue-exact-zero: ${a.id} left $it" },
            )
        }
    }

    /**
     * Upper bound on evaluations: per account one `onOpen`, two per customer posting and, per day,
     * at most one per schedule — and a revision registers at most one `onOpen` hook's worth of them.
     */
    fun evaluationBound(portfolio: ReplayPortfolio, range: ReplayRange): Long =
        portfolio.accounts.sumOf { 1L + 2L * it.postings.size + range.days * IrLimits.MAX_RULES_PER_HOOK }

    /**
     * Accrues every distinct opening balance of the portfolio (plus a cent either side of each tier
     * edge) on the range's first day and checks the accrual never falls as the balance rises.
     */
    private fun tierViolation(revision: ProductRevisionIr, portfolio: ReplayPortfolio, range: ReplayRange): String? {
        val interest = revision.interest ?: return null
        val tag = revision.hooks[Hook.SCHEDULED].orEmpty().firstOrNull { it.action == Action.AccrueInterest }?.trigger
            ?: return null
        val edges = interest.tiers.flatMap { listOfNotNull(it.from, it.to) }
            .flatMap { listOf(it - CENT, it, it + CENT) }
        val balances = (portfolio.accounts.map { it.initialState.balance } + edges)
            .filter { it.signum() >= 0 }.distinct().sorted()
        val clock = ProductClock(range.from.atStartOfDay(range.zone).toInstant(), range.zone)
        var previous = BigDecimal.ZERO
        var previousBalance = BigDecimal.ZERO
        for (b in balances) {
            val state = ProductState(currency = revision.currency, balance = b, openedOn = range.from.minusYears(1))
            val accrued = interpreter.evaluate(revision, state, ProductEvent(Hook.SCHEDULED, tag = tag), clock)
                .filterIsInstance<Instruction.Post>().filter { it.ruleId == interest.ruleId }
                .sumOf { p -> p.lines.first().amount }
            if (accrued < previous) return "balance $b accrues $accrued < $previous at $previousBalance"
            previous = accrued
            previousBalance = b
        }
        return null
    }

    private val CENT = BigDecimal("0.01")
}

/** One scenario run: the replay, how many day ends the shadow book proved, and every invariant violated. */
data class ProductReplayReport(
    val case: ProductReplayScenario.ReferenceCase,
    val result: ReplayResult,
    val daysChecked: Int,
    val evaluationBound: Long,
    val violations: List<String>,
    val findings: List<ProductDebitBelowFloor>,
    /** Per account: how the accrued-interest-payable position moved, and each capitalisation's residue. */
    val closures: Map<String, CapitalisationResidueTracker.Closure> = emptyMap(),
    /** Named IR-version limitations this run exhibited, e.g. [ProductReplayScenario.V1_CAPITALISATION_RESIDUE]. */
    val limitations: Set<String> = emptySet(),
)

/** An account the product's own debits ([rules]) took below its overdraft floor, down to [minBalance]. */
data class ProductDebitBelowFloor(val account: String, val minBalance: BigDecimal, val rules: List<String>)
