// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.ProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import com.openbank.libs.product.replay.BehaviourDiff
import com.openbank.libs.product.replay.DiffOptions
import com.openbank.libs.product.replay.ProductBehaviourDiff
import com.openbank.libs.product.replay.ReplayAccount
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayPosting
import com.openbank.libs.product.replay.ReplayRange
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId

/**
 * The one input document of `obp diff --behavioural` and MCP `product_diff` (ADR-0352 §11.1, §12),
 * parsed into the arguments of the canonical [ProductBehaviourDiff]:
 *
 * ```json
 * {
 *   "range": {"from": "2026-01-01", "to": "2026-03-31", "zone": "UTC"},
 *   "materialityThreshold": "1.00",
 *   "seed": "42",
 *   "accounts": [
 *     {"id": "acc-1",
 *      "initialState": {"currency": "EUR", "balance": "500.00", "openedOn": "2026-01-01"},
 *      "postings": [{"on": "2026-01-15", "kind": "DEPOSIT", "direction": "CREDIT", "amount": "100.00"}]}
 *   ]
 * }
 * ```
 *
 * `range` and `accounts` are required; `materialityThreshold` (decimal string, default `1.00`) and
 * `seed` (integer or integer string) are optional. `initialState` is the golden scenario's state
 * grammar. Strict and total: an unknown member, a missing or mistyped field, or a value a
 * `ReplayModel` invariant rejects is a [ProductInputException] naming the field's path — never a
 * partial parse.
 */
object BehaviouralDiffInput {

    /**
     * The work budget of one diff (the MCP tool runs it in-process on caller input). Replay cost is
     * linear in account-days, so that product is the binding limit; the others bound parse cost.
     */
    const val MAX_ACCOUNTS: Int = 10_000
    const val MAX_POSTINGS_PER_ACCOUNT: Int = 1_000
    const val MAX_POSTINGS: Int = 100_000
    const val MAX_RANGE_DAYS: Long = 3_660
    const val MAX_ACCOUNT_DAYS: Long = 1_000_000

    /** Monetary decimal bounds: at most [MAX_SCALE] fraction digits and [MAX_INTEGER_DIGITS] integer digits. */
    const val MAX_SCALE: Int = 12
    const val MAX_INTEGER_DIGITS: Int = 18

    /** The parsed document: exactly the arguments of [ProductBehaviourDiff.diff]. */
    data class Parsed(val portfolio: ReplayPortfolio, val range: ReplayRange, val options: DiffOptions)

    fun parse(json: String): Parsed {
        val root = obj(
            try {
                IrJson.parse(json)
            } catch (e: ProductIrValidationException) {
                throw ProductInputException("portfolio is not valid JSON: ${e.problems.first().message}", e)
            },
            "portfolio",
            setOf("range", "materialityThreshold", "seed", "accounts"),
        )
        val rangeTree = obj(root["range"], "portfolio.range", setOf("from", "to", "zone"))
        val range = field("portfolio.range") {
            ReplayRange(
                date(rangeTree["from"], "portfolio.range.from"),
                date(rangeTree["to"], "portfolio.range.to"),
                field("portfolio.range.zone") { ZoneId.of(text(rangeTree["zone"], "portfolio.range.zone")) },
            )
        }
        budget(
            range.days <= MAX_RANGE_DAYS,
            "portfolio.range",
            "${range.days} days exceeds MAX_RANGE_DAYS $MAX_RANGE_DAYS",
        )
        val options = root["materialityThreshold"]?.let {
            field("portfolio.materialityThreshold") {
                DiffOptions(decimal(it, "portfolio.materialityThreshold", nonNegative = true))
            }
        } ?: DiffOptions()
        val seed = root["seed"]?.let { field("portfolio.seed") { decimal(it, "portfolio.seed").longValueExact() } }
        val accountTrees = list(root["accounts"], "portfolio.accounts")
        budget(
            accountTrees.size <= MAX_ACCOUNTS,
            "portfolio.accounts",
            "${accountTrees.size} accounts exceeds MAX_ACCOUNTS $MAX_ACCOUNTS",
        )
        budget(
            accountTrees.size.toLong() * range.days <= MAX_ACCOUNT_DAYS,
            "portfolio",
            "${accountTrees.size} accounts x ${range.days} days exceeds MAX_ACCOUNT_DAYS $MAX_ACCOUNT_DAYS",
        )
        val accounts = accountTrees.mapIndexed { i, a -> account(a, "portfolio.accounts[$i]") }
        val postings = accounts.sumOf { it.postings.size }
        budget(postings <= MAX_POSTINGS, "portfolio.accounts", "$postings postings exceeds MAX_POSTINGS $MAX_POSTINGS")
        val portfolio = field("portfolio.accounts") { ReplayPortfolio(accounts, seed) }
        return Parsed(portfolio, range, options)
    }

    /**
     * Parses [inputJson] and runs the canonical diff. A diff that is not `valid` (a run did not
     * conserve money — an interpreter defect) is returned as-is; the surface must render it with
     * [invalidReport], never as a result.
     */
    fun diff(
        revA: ProductRevisionIr,
        revB: ProductRevisionIr,
        inputJson: String,
        arithmetic: ProductArithmetic,
    ): BehaviourDiff {
        val input = parse(inputJson)
        return ProductBehaviourDiff(
            ProductInterpreter(arithmetic),
        ).diff(revA, revB, input.portfolio, input.range, input.options)
    }

    /** The error every surface reports for a diff whose `valid` is false. */
    fun invalidReport(diff: BehaviourDiff): Map<String, Any?> = mapOf(
        "ok" to false,
        "error" to "behavioural diff is not valid: a replay did not conserve money (interpreter defect)",
        "conservation" to diff.tree["conservation"],
    )

    private fun account(v: Any?, path: String): ReplayAccount {
        val t = obj(v, path, setOf("id", "initialState", "postings"))
        val state = obj(t["initialState"], "$path.initialState", null)
        val postingTrees = list(t["postings"], "$path.postings")
        budget(
            postingTrees.size <= MAX_POSTINGS_PER_ACCOUNT,
            "$path.postings",
            "${postingTrees.size} postings exceeds MAX_POSTINGS_PER_ACCOUNT $MAX_POSTINGS_PER_ACCOUNT",
        )
        val postings = postingTrees.mapIndexed { i, p -> posting(p, "$path.postings[$i]") }
        return field(path) {
            ReplayAccount(
                text(t["id"], "$path.id"),
                field("$path.initialState") {
                    PortfolioFixture.state(state)
                }.also { monetaryState(it, "$path.initialState") },
                postings,
            )
        }
    }

    private fun posting(v: Any?, path: String): ReplayPosting {
        val t = obj(v, path, setOf("on", "kind", "direction", "amount"))
        return ReplayPosting(
            date(t["on"], "$path.on"),
            Posting(
                field("$path.kind") { EventKind.valueOf(text(t["kind"], "$path.kind")) },
                field("$path.direction") { PostingDirection.valueOf(text(t["direction"], "$path.direction")) },
                decimal(t["amount"], "$path.amount", nonNegative = true),
            ),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun obj(v: Any?, path: String, allowed: Set<String>?): Map<String, Any?> {
        val m = v as? Map<String, Any?> ?: throw ProductInputException("$path must be a JSON object")
        if (allowed != null) {
            val unknown = m.keys - allowed
            if (unknown.isNotEmpty()) throw ProductInputException("$path: unknown member(s) ${unknown.sorted()}")
        }
        return m
    }
}

private fun list(v: Any?, path: String): List<Any?> =
    v as? List<Any?> ?: throw ProductInputException("$path must be a JSON array")

private fun text(v: Any?, path: String): String =
    (v as? String)?.takeIf { it.isNotBlank() } ?: throw ProductInputException("$path must be a non-blank string")

private fun date(v: Any?, path: String): LocalDate = field(path) { LocalDate.parse(text(v, path)) }

private fun decimal(v: Any?, path: String, nonNegative: Boolean = false): BigDecimal {
    val d = field(path) {
        when (v) {
            is BigDecimal -> v
            is String -> BigDecimal(v)
            is Number -> BigDecimal(v.toString())
            else -> throw ProductInputException("$path must be a decimal string")
        }
    }
    monetary(d, path)
    if (nonNegative && d.signum() < 0) throw ProductInputException("$path must not be negative")
    return d
}

/** Rejects a decimal outside monetary bounds before any arithmetic sees it (`1e999999999` is legal JSON). */
private fun monetary(d: BigDecimal, path: String) {
    val scale = d.scale()
    if (scale < 0 || scale > BehaviouralDiffInput.MAX_SCALE) {
        throw ProductInputException("$path: scale $scale outside 0..${BehaviouralDiffInput.MAX_SCALE}")
    }
    if (d.precision() - scale > BehaviouralDiffInput.MAX_INTEGER_DIGITS) {
        throw ProductInputException("$path: more than ${BehaviouralDiffInput.MAX_INTEGER_DIGITS} integer digits")
    }
}

/** Every decimal of a parsed golden-grammar state, held to the same monetary bounds. */
private fun monetaryState(s: ProductState, path: String) {
    monetary(s.balance, "$path.balance")
    monetary(s.accruedInterest, "$path.accruedInterest")
    s.monthlyTurnover?.let { monetary(it, "$path.monthlyTurnover") }
    s.aggregatePocketBalance?.let { monetary(it, "$path.aggregatePocketBalance") }
    s.events.forEachIndexed { i, e -> monetary(e.amount, "$path.events[$i].amount") }
    s.balanceSamples.forEachIndexed { i, b -> monetary(b.balance, "$path.balanceSamples[$i].balance") }
    s.parameters.forEach { (k, v) -> monetary(v, "$path.parameters.$k") }
}

private fun budget(ok: Boolean, path: String, message: String) {
    if (!ok) throw ProductInputException("$path: $message")
}

/**
 * Runs [parse]; any non-input failure becomes a [ProductInputException] naming [path]. Errors propagate.
 * Generic on purpose: nothing in [parse] evaluates a revision, so every failure (format, enum, model
 * invariant, missing key) is the caller's input error.
 */
@Suppress("TooGenericExceptionCaught")
private fun <T> field(path: String, parse: () -> T): T = try {
    parse()
} catch (e: ProductInputException) {
    throw e
} catch (e: RuntimeException) {
    throw ProductInputException("$path: ${e.message ?: e::class.simpleName}", e)
}
