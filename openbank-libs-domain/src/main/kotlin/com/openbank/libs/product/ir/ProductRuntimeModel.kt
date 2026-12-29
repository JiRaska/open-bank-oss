// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.ir

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.RoundingPolicy
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The only clock the interpreter may read (ADR-0100, ADR-0352 §3). Supplied by the caller per evaluation. */
data class ProductClock(val now: Instant, val zone: ZoneId) {
    fun today(): LocalDate = now.atZone(zone).toLocalDate()
}

/** One historical account event the predicate language can inspect. */
data class AccountEvent(val kind: EventKind, val at: LocalDate, val amount: BigDecimal)

/** A balance observation; `balanceMin(window)` is the minimum over the samples inside the window. */
data class BalanceSample(val on: LocalDate, val balance: BigDecimal)

/**
 * What a borrower owes RIGHT NOW, per component. Only amounts already due belong here: principal of a
 * future instalment is not due, so a repayment beyond this is an excess the interpreter rejects, and an
 * early settlement stays the consumer's own, separately regulated flow.
 *
 * No component has a default: a caller that forgets one must not have it read as nothing owed. Amounts
 * carry the scale of the currency's minor unit; the interpreter posts them as given and never rounds them.
 */
data class LoanDue(
    val fees: BigDecimal,
    val penalty: BigDecimal,
    val interest: BigDecimal,
    val principal: BigDecimal,
) {
    init {
        require(RepaymentComponent.entries.all { of(it).signum() >= 0 }) { "a due amount must not be negative: $this" }
    }

    fun of(component: RepaymentComponent): BigDecimal = when (component) {
        RepaymentComponent.FEES -> fees
        RepaymentComponent.PENALTY -> penalty
        RepaymentComponent.INTEREST -> interest
        RepaymentComponent.PRINCIPAL -> principal
    }

    /** This debt after [amount] of [component] was settled; settling more than is due is refused. */
    fun settle(component: RepaymentComponent, amount: BigDecimal): LoanDue = when (component) {
        RepaymentComponent.FEES -> copy(fees = fees - amount)
        RepaymentComponent.PENALTY -> copy(penalty = penalty - amount)
        RepaymentComponent.INTEREST -> copy(interest = interest - amount)
        RepaymentComponent.PRINCIPAL -> copy(principal = principal - amount)
    }
}

/**
 * Everything the interpreter may know about the account (ADR-0352 §3: state in, instructions out).
 * It is a snapshot the consumer assembles; the interpreter never reads anything else.
 *
 * **Balance contract for the posting hooks.** On `PRE_POSTING`, [balance] is the balance BEFORE the
 * customer posting in the event (the hook decides whether it may happen; `PROJECTED_BALANCE` adds it).
 * On `POST_POSTING`, [balance] is the balance AFTER that posting has been applied. `ProductReplay`, the
 * golden runner and the toolkit's portfolio replay all apply the posting between the two hooks. IR v2's
 * running balance relies on this: a consumer that passed a pre-posting balance to `POST_POSTING` would
 * let a v2 fee floor ignore the posting. The exception is a loan repayment: `ALLOCATE_REPAYMENT` settles
 * [loanDue] with it, so it never becomes part of [balance], although `PROJECTED_BALANCE` still adds it.
 */
data class ProductState(
    val currency: String,
    val balance: BigDecimal,
    val accruedInterest: BigDecimal = BigDecimal.ZERO,
    val openedOn: LocalDate,
    val segment: String? = null,
    val monthlyTurnover: BigDecimal? = null,
    val aggregatePocketBalance: BigDecimal? = null,
    val events: List<AccountEvent> = emptyList(),
    val balanceSamples: List<BalanceSample> = emptyList(),
    /** Parameter overrides applied by earlier `Reprice` instructions (`interest.rate` …). */
    val parameters: Map<String, BigDecimal> = emptyMap(),
    /** Loans only: what is due before the repayment. Null for a deposit, or when the consumer has no balances. */
    val loanDue: LoanDue? = null,
    /**
     * Term deposits: end of the CURRENT term, as last scheduled. Null means the first term, which ends
     * `termMonths` after [openedOn]. Read by IR v2 only; a consumer that rolls deposits over must supply it.
     */
    val maturesOn: LocalDate? = null,
)

enum class PostingDirection { DEBIT, CREDIT }

/** The posting a `prePosting` / `postPosting` hook is asked about: a customer movement, signed by [direction]. */
data class Posting(val kind: EventKind, val direction: PostingDirection, val amount: BigDecimal)

/** What triggered this evaluation. Exactly the fields the [hook] needs; the rest are null. */
data class ProductEvent(
    val hook: Hook,
    /** `scheduled` only: the schedule tag that fired. */
    val tag: String? = null,
    /** `prePosting` / `postPosting` only. */
    val posting: Posting? = null,
    /** `onParameterChange` only. */
    val parameter: String? = null,
    val newValue: BigDecimal? = null,
)

/** One side of a balanced posting. [amount] is positive; [direction] says which side. */
data class PostingLine(
    val accountingClass: AccountingClass,
    val direction: PostingDirection,
    val amount: BigDecimal,
    val currency: String,
)

/**
 * The closed instruction set (ADR-0352 §2). Every instruction names the rule that produced it, the
 * revision it was produced under and the IR version the revision was written in.
 */
sealed interface Instruction {
    val ruleId: String
    val revisionHash: String
    val irVersion: Int

    data class Post(
        override val ruleId: String,
        override val revisionHash: String,
        override val irVersion: Int,
        val lines: List<PostingLine>,
        val narrative: String,
    ) : Instruction {
        /** Money conservation: per currency, debits equal credits. Checked by the interpreter before it returns. */
        fun isBalancedPerCurrency(): Boolean = lines.groupBy { it.currency }.values.all { ls ->
            val debit = ls.filter { it.direction == PostingDirection.DEBIT }.fold(BigDecimal.ZERO) { a, l ->
                a +
                    l.amount
            }
            val credit = ls.filter { it.direction == PostingDirection.CREDIT }.fold(BigDecimal.ZERO) { a, l ->
                a +
                    l.amount
            }
            debit.compareTo(credit) == 0
        }
    }

    data class Reject(
        override val ruleId: String,
        override val revisionHash: String,
        override val irVersion: Int,
        val reasonCode: String,
    ) : Instruction

    data class Schedule(
        override val ruleId: String,
        override val revisionHash: String,
        override val irVersion: Int,
        val hook: Hook,
        val tag: String,
        val cadence: Cadence,
        /** First firing date for a date-bound cadence (`AT_MATURITY`); null for a pure cadence. */
        val at: LocalDate?,
    ) : Instruction

    data class Notify(
        override val ruleId: String,
        override val revisionHash: String,
        override val irVersion: Int,
        val templateId: String,
        val variables: Map<String, String>,
    ) : Instruction

    data class Reprice(
        override val ruleId: String,
        override val revisionHash: String,
        override val irVersion: Int,
        val parameter: String,
        val value: BigDecimal,
    ) : Instruction
}

/**
 * The interest and penalty arithmetic the interpreter delegates to (ADR-0352 §5: the primitives
 * live in `openbank-libs-finance`, which depends on this module, so the interpreter sees them
 * through this port and computes nothing itself). `openbank-libs-finance` provides the one
 * implementation; a test may provide another.
 */
interface ProductArithmetic {
    /** One day's accrual on [balance] at [annualRate] for the period `[date, date + 1)`. */
    fun dailyAccrual(
        balance: BigDecimal,
        annualRate: BigDecimal,
        dayCount: IrDayCount,
        date: LocalDate,
        accrualRounding: RoundingPolicy,
    ): BigDecimal

    /** One day's marginal tiered accrual: each band of [balance] earns its own tier rate. */
    fun tieredDailyAccrual(
        balance: BigDecimal,
        tiers: List<Tier>,
        dayCount: IrDayCount,
        date: LocalDate,
        accrualRounding: RoundingPolicy,
    ): BigDecimal

    /** The amount a capitalisation posts from [accrued], at the currency's posting scale. */
    fun capitalise(accrued: BigDecimal, currency: CurrencyCode, postingRounding: RoundingPolicy): BigDecimal

    /**
     * IR v2 `capitalisationRounding: DOWN` (#14210): the whole minor units of [accrued], truncated
     * toward zero, so the posted amount never exceeds what has accrued. No [RoundingPolicy] names
     * "currency scale, DOWN", and adding one would widen the v1 schema's closed `roundingPolicy` enum,
     * which is immutable — so the rule is stated here, once, rather than as a new policy.
     */
    fun capitaliseTruncated(accrued: BigDecimal, currency: CurrencyCode): BigDecimal =
        accrued.setScale(currency.defaultFractionDigits, RoundingMode.DOWN)

    /** Early-withdrawal penalty as a rate of the withdrawn [amount]. */
    fun penaltyByRate(
        amount: BigDecimal,
        rate: BigDecimal,
        currency: CurrencyCode,
        postingRounding: RoundingPolicy,
    ): BigDecimal

    /** Early-withdrawal penalty as a forfeited [fraction] of the [accrued] interest. */
    fun forfeitedInterest(
        accrued: BigDecimal,
        fraction: BigDecimal,
        currency: CurrencyCode,
        postingRounding: RoundingPolicy,
    ): BigDecimal
}

/** Thrown when an evaluation would exceed [IrLimits.MAX_INSTRUCTIONS_PER_EVALUATION] or emit an unbalanced `Post`. */
class ProductEvaluationException(message: String) : IllegalStateException(message)
