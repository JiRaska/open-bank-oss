// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.replay.ReplayAccount
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayPosting
import com.openbank.libs.product.replay.ReplayRange
import java.math.BigDecimal
import java.time.LocalDate

/**
 * A recorded account history in the portfolio-fixture grammar ([ProductToolkit.simulate]'s
 * `{"zone", "accounts": [{"id", "state", "steps"}]}`), read as a [ReplayPortfolio] for the
 * repricing backtest (ADR-0352 §11.4, phase 4).
 *
 * A replay fires `onOpen` and every schedule itself, so a recorded history contributes only the
 * customer movements: every step must be a `prePosting` step carrying a `posting`, dated inside the
 * range. Anything else is refused rather than silently dropped, because a backtest that ignored part
 * of its input would report a smaller effect than the history implies.
 */
object RecordedPortfolio {

    /** The portfolio and the range it is replayed over; the range's zone is the fixture's `zone`. */
    data class Parsed(val portfolio: ReplayPortfolio, val range: ReplayRange)

    /** Hard input bounds, checked before any replay so a request cannot buy unbounded CPU. */
    data class Limits(
        val maxAccounts: Int,
        val maxRangeDays: Long,
        val maxAccountDays: Long,
        val maxPostingsPerAccount: Int,
    )

    /** Throws [ProductInputException] (an [IllegalArgumentException]) naming the first problem. */
    fun parse(portfolioJson: String, from: LocalDate, to: LocalDate, limits: Limits): Parsed {
        requireStrictSteps(portfolioJson)
        val fixture = PortfolioFixture.parse(portfolioJson)
        val range = input { ReplayRange(from, to, fixture.zone) }
        check(range.days <= limits.maxRangeDays) { "range of ${range.days} days exceeds ${limits.maxRangeDays}" }
        val n = fixture.accounts.size
        check(n in 1..limits.maxAccounts) { "portfolio must hold 1..${limits.maxAccounts} accounts, got $n" }
        check(n.toLong() * range.days <= limits.maxAccountDays) {
            "$n accounts x ${range.days} days exceeds ${limits.maxAccountDays} account-days"
        }
        val accounts = fixture.accounts.mapIndexed { i, a ->
            val id = a.id as? String ?: fail("accounts[$i].id must be a string")
            check(a.steps.size <= limits.maxPostingsPerAccount) {
                "account $id: ${a.steps.size} steps exceeds ${limits.maxPostingsPerAccount}"
            }
            val postings = a.steps.mapIndexed { j, step ->
                val posting = step.event.posting?.takeIf { step.event.hook == Hook.PRE_POSTING }
                    ?: fail("account $id step $j: a recorded history carries only prePosting steps with a posting")
                val on = step.at.atZone(fixture.zone).toLocalDate()
                check(!on.isBefore(range.from) && !on.isAfter(range.to)) {
                    "account $id step $j: $on is outside ${range.from}..${range.to}"
                }
                ReplayPosting(on, posting)
            }
            input { ReplayAccount(id, a.state, postings) }
        }
        return Parsed(input { ReplayPortfolio(accounts) }, range)
    }

    /**
     * The fixture grammar is lenient for hand-written golden scenarios (an absent amount reads as zero,
     * an unknown step member is ignored). A recorded history must not be: every step is exactly
     * `{at, hook: "prePosting", posting: {kind, direction, amount}}`, the amount is a strictly positive
     * decimal (the direction carries the sign; a zero movement is not a movement), and the kind is a
     * customer movement. `INTEREST`, `FEE` and `PENALTY` are what the replayed revision itself posts
     * from its schedules, so accepting them as input would count them twice.
     */
    private fun requireStrictSteps(portfolioJson: String) {
        val root = try {
            IrJson.parse(portfolioJson)
        } catch (e: ProductIrValidationException) {
            throw ProductInputException("portfolio is not valid JSON: ${e.problems.first().message}", e)
        } as? Map<*, *> ?: fail("portfolio must be a JSON object")
        (root["accounts"] as? List<*>).orEmpty().forEachIndexed { i, account ->
            ((account as? Map<*, *>)?.get("steps") as? List<*>).orEmpty().forEachIndexed { j, step ->
                val where = "accounts[$i].steps[$j]"
                strictStep(step as? Map<*, *> ?: fail("$where must be an object"), where)
            }
        }
    }

    private fun strictStep(step: Map<*, *>, at: String) {
        check(step["hook"] == "prePosting") { "$at: a recorded history carries only prePosting steps" }
        check(step.keys == STEP_KEYS) { "$at must carry exactly ${STEP_KEYS.sorted()}, got ${step.keys}" }
        val posting = step["posting"] as? Map<*, *> ?: fail("$at.posting must be an object")
        check(posting.keys == POSTING_KEYS) { "$at.posting must carry exactly ${POSTING_KEYS.sorted()}" }
        check(posting["kind"] in CUSTOMER_KINDS) {
            "$at.posting.kind must be a customer movement ${CUSTOMER_KINDS.sorted()}, got ${posting["kind"]}"
        }
        val amount = when (val a = posting["amount"]) {
            is BigDecimal -> a
            is String -> a.takeUnless(IrJson::isTooLong)?.toBigDecimalOrNull()
            else -> null
        }
        check(amount != null && amount.signum() > 0) { "$at.posting.amount must be a positive decimal" }
    }

    private val STEP_KEYS = setOf("at", "hook", "posting")
    private val POSTING_KEYS = setOf("kind", "direction", "amount")

    /** Movements a customer makes; everything else in `EventKind` is posted by the product itself. */
    val CUSTOMER_KINDS: Set<String> = setOf(
        EventKind.DEPOSIT,
        EventKind.WITHDRAWAL,
        EventKind.CARD_PAYMENT,
        EventKind.TRANSFER_OUT,
        EventKind.TRANSFER_IN,
    ).map { it.name }.toSet()

    private inline fun check(ok: Boolean, message: () -> String) {
        if (!ok) fail(message())
    }

    private fun fail(message: String): Nothing = throw ProductInputException(message)

    private inline fun <T> input(build: () -> T): T = try {
        build()
    } catch (e: ProductInputException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw ProductInputException(e.message ?: "invalid portfolio", e)
    }
}
