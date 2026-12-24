// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.replay

import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.LoanDue
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import com.openbank.libs.product.replay.ReplayAccount
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayPosting
import com.openbank.libs.product.replay.ReplayRange
import com.openbank.productcatalog.application.SyntheticPortfolioSource
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.time.LocalDate
import java.util.SplittableRandom

/**
 * The publish gate's server-side synthetic portfolio: a pure function of its arguments.
 *
 * The phase-4 generator (`SyntheticPortfolio` in openbank-libs-testing) is built on kotest and that
 * module must never reach a service's production classpath, so this is a deliberately small
 * production port of the same shape: a skewed balance distribution (most holdings small, a long
 * tail), some holdings opened inside the range, and four behaviour classes (saver, salaried, spender,
 * dormant) with month-end credits, so schedules and postings meet on the same days. Debits never
 * exceed the running balance: the gate measures the revision, not the overdraft rule.
 *
 * When any replayed revision allocates repayments, every holding is a loan instead: it owes principal and
 * mostly also fees, penalty and interest, and is repaid monthly. Half are cleared, some after an attempt to
 * pay more than is owed. The other half stop at a point spread evenly over the whole debt: only a loan that
 * stops between two components shows that their order changed, because what is settled in full adds up the
 * same in every order. For the same reason half of the loans owe similar amounts of every component. A
 * quarter also carry one outgoing posting, so that posting rules are replayed in both directions.
 *
 * Not covered: what is due does not grow during the replay, because the instalment plan is the consumer's
 * and not part of the revision; and when only one of two revisions allocates, the other is replayed on
 * these loans too, which exercises a deposit revision poorly.
 */
@ApplicationScoped
class SyntheticPublishPortfolio : SyntheticPortfolioSource {

    override fun generate(
        seed: Long,
        size: Int,
        currency: String,
        range: ReplayRange,
        replayed: List<ProductRevisionIr>,
    ): ReplayPortfolio {
        require(size > 0) { "size must be positive" }
        val random = SplittableRandom(seed)
        val loans = replayed.any { it.repayment != null }
        val holdings = (0 until size).map { i ->
            val id = "syn-%06d".format(i)
            if (loans) {
                loan(id, random.split(), currency, range.from, range.to)
            } else {
                holding(id, random.split(), currency, range.from, range.to)
            }
        }
        return ReplayPortfolio(holdings, seed)
    }

    private fun holding(
        id: String,
        random: SplittableRandom,
        currency: String,
        from: LocalDate,
        to: LocalDate,
    ): ReplayAccount {
        val band = BANDS.first { random.nextInt(PERCENT) < it.first }
        val balance = cents(random.nextLong(band.second, band.third))
        val opensInside = random.nextInt(PERCENT) < OPENS_INSIDE_PERCENT
        val days = from.until(to).days.coerceAtLeast(0)
        val openedOn = if (opensInside) {
            from.plusDays(random.nextInt(days + 1).toLong())
        } else {
            from.minusDays(random.nextInt(MIN_AGE_DAYS, MAX_AGE_DAYS).toLong())
        }
        val pattern = random.nextInt(PATTERNS)
        val salary = cents(random.nextLong(SALARY_MIN_CENTS, SALARY_MAX_CENTS))
        val start = if (openedOn.isAfter(from)) openedOn else from
        return ReplayAccount(
            id,
            ProductState(currency = currency, balance = balance, openedOn = openedOn),
            postings(pattern, balance, salary, start, to, random),
        )
    }

    private fun loan(
        id: String,
        random: SplittableRandom,
        currency: String,
        from: LocalDate,
        to: LocalDate,
    ): ReplayAccount {
        val evenly = random.nextBoolean()
        val due = LoanDue(
            fees = sometimes(random, LOAN_FEE_MAX_CENTS),
            penalty = sometimes(random, LOAN_FEE_MAX_CENTS),
            interest = sometimes(random, if (evenly) LOAN_FEE_MAX_CENTS else LOAN_INTEREST_MAX_CENTS),
            principal = cents(random.nextLong(1, if (evenly) LOAN_FEE_MAX_CENTS else LOAN_PRINCIPAL_MAX_CENTS)),
        )
        val state = ProductState(
            currency = currency,
            balance = BigDecimal.ZERO,
            openedOn = from.minusDays(random.nextInt(MIN_AGE_DAYS, MAX_AGE_DAYS).toLong()),
            loanDue = due,
        )
        return ReplayAccount(id, state, repayments(due, from, to, random))
    }

    private fun sometimes(random: SplittableRandom, maxCents: Long): BigDecimal =
        if (random.nextInt(PERCENT) < COMPONENT_DUE_PERCENT) cents(random.nextLong(1, maxCents)) else cents(0)

    /** Month-end repayments that add up to the whole debt or to a random part of it. */
    private fun repayments(
        due: LoanDue,
        from: LocalDate,
        to: LocalDate,
        random: SplittableRandom,
    ): List<ReplayPosting> {
        val debt = (due.fees + due.penalty + due.interest + due.principal).unscaledValue().toLong()
        val clears = debt == 1L || random.nextBoolean()
        val overpays = clears && random.nextBoolean()
        val withdraws = random.nextInt(LOAN_DEBIT_ONE_IN) == 0
        var left = if (clears) debt else random.nextLong(1, debt)
        val monthEnds = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }
            .filter { it.dayOfMonth == it.lengthOfMonth() }.toList()
        val out = ArrayList<ReplayPosting>()
        fun post(on: LocalDate, kind: EventKind, direction: PostingDirection, amount: Long) {
            out += ReplayPosting(on, Posting(kind, direction, cents(amount)))
        }
        for ((i, on) in monthEnds.withIndex()) {
            if (i == 0 && withdraws) {
                post(on, EventKind.WITHDRAWAL, PostingDirection.DEBIT, random.nextLong(1, LOAN_FEE_MAX_CENTS))
            }
            if (left == 0L) break
            val last = i == monthEnds.lastIndex || random.nextInt(CLEAR_ONE_IN) == 0
            val part = if (last) left else random.nextLong(1, left / REPAYMENT_PARTS + 2).coerceAtMost(left)
            if (last && overpays) post(on, EventKind.TRANSFER_IN, PostingDirection.CREDIT, left + 1)
            post(on, EventKind.TRANSFER_IN, PostingDirection.CREDIT, part)
            left -= part
        }
        return out
    }

    private fun postings(
        pattern: Int,
        opening: BigDecimal,
        salary: BigDecimal,
        start: LocalDate,
        to: LocalDate,
        random: SplittableRandom,
    ): List<ReplayPosting> {
        if (pattern == DORMANT) return emptyList()
        val out = ArrayList<ReplayPosting>()
        var running = opening
        var day = start
        while (!day.isAfter(to)) {
            if (day.dayOfMonth == day.lengthOfMonth()) {
                out += ReplayPosting(day, Posting(EventKind.DEPOSIT, PostingDirection.CREDIT, salary))
                running += salary
            }
            val debit = when (pattern) {
                SPENDER -> if (random.nextInt(SPEND_ONE_IN) == 0) {
                    Posting(EventKind.CARD_PAYMENT, PostingDirection.DEBIT, cents(random.nextLong(1, SPEND_MAX_CENTS)))
                } else {
                    null
                }
                SALARIED -> if (random.nextInt(WITHDRAW_ONE_IN) == 0) {
                    Posting(EventKind.WITHDRAWAL, PostingDirection.DEBIT, cents(random.nextLong(1, WITHDRAW_MAX_CENTS)))
                } else {
                    null
                }
                else -> null
            }
            if (debit != null && debit.amount <= running) {
                out += ReplayPosting(day, debit)
                running -= debit.amount
            }
            day = day.plusDays(1)
        }
        return out
    }

    private fun cents(n: Long): BigDecimal = BigDecimal.valueOf(n, 2)

    private companion object {
        private const val PERCENT = 100
        private const val OPENS_INSIDE_PERCENT = 20
        private const val MIN_AGE_DAYS = 31
        private const val MAX_AGE_DAYS = 2000
        private const val PATTERNS = 4
        private const val SALARIED = 1
        private const val SPENDER = 2
        private const val DORMANT = 3
        private const val SPEND_ONE_IN = 4
        private const val WITHDRAW_ONE_IN = 30
        private const val SPEND_MAX_CENTS = 20_000L
        private const val WITHDRAW_MAX_CENTS = 50_000L
        private const val SALARY_MIN_CENTS = 90_000L
        private const val SALARY_MAX_CENTS = 600_000L
        private const val COMPONENT_DUE_PERCENT = 80
        private const val LOAN_FEE_MAX_CENTS = 10_000L
        private const val LOAN_INTEREST_MAX_CENTS = 100_000L
        private const val LOAN_PRINCIPAL_MAX_CENTS = 1_000_000L
        private const val CLEAR_ONE_IN = 12
        private const val REPAYMENT_PARTS = 4
        private const val LOAN_DEBIT_ONE_IN = 4

        /** Cumulative percent, then a balance band in cents: 35 % under 1 000, 40 % to 10 000, 20 % to 100 000, 5 % tail. */
        private val BANDS = listOf(
            Triple(35, 0L, 100_000L),
            Triple(75, 100_000L, 1_000_000L),
            Triple(95, 1_000_000L, 10_000_000L),
            Triple(100, 10_000_000L, 200_000_000L),
        )
    }
}
