// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.ProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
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
 * `range` and `accounts` are required; postings must fall inside `range`; `materialityThreshold`
 * (decimal string, default `1.00`) and `seed` (integer or integer string) are optional.
 * `initialState` is the golden scenario's state grammar. Strict and total: an unknown member, a
 * missing or mistyped field, or a value a `ReplayModel` invariant rejects is a
 * [ProductInputException] naming the field's path — never a partial parse.
 */
object BehaviouralDiffInput {

    /**
     * The work budget of one diff (the MCP tool runs it in-process on caller input). Replay cost is
     * about linear in account-days, so that product is the binding limit. The cap was chosen from
     * `com.openbank.libs.perf.BehaviouralDiffBudgetTiming` (savings-fixed vs a repriced copy, one
     * year, 199 655 account-days): ~1.6-2.7 s across six timed runs in two builds on a developer
     * laptop, 2026-12-11; rerun it to re-measure. Its fixture is one ordinary product; a revision
     * with more schedules costs more per day, unmeasured. [MAX_DOCUMENT_CHARS] bounds the account and
     * posting counts (an account is ~90 characters), so they need no limit of their own.
     */
    const val MAX_POSTINGS_PER_ACCOUNT: Int = 1_000
    const val MAX_RANGE_DAYS: Long = 3_660
    const val MAX_ACCOUNT_DAYS: Long = 200_000

    /** The document itself, in characters — the MCP argument bound, applied on every surface. */
    const val MAX_DOCUMENT_CHARS: Int = 262_144

    /**
     * A transport safety ceiling, not the bound: a UTF-16 char is at most 4 UTF-8 bytes, so a document
     * within [MAX_DOCUMENT_CHARS] never exceeds it. Surfaces refuse larger input before reading it.
     */
    const val MAX_DOCUMENT_CEILING: Int = 4 * MAX_DOCUMENT_CHARS

    /** Monetary decimal bounds: at most [MAX_SCALE] fraction digits and [MAX_INTEGER_DIGITS] integer digits. */
    const val MAX_SCALE: Int = 12
    const val MAX_INTEGER_DIGITS: Int = 18

    /** The parsed document: exactly the arguments of [ProductBehaviourDiff.diff]. */
    data class Parsed(val portfolio: ReplayPortfolio, val range: ReplayRange, val options: DiffOptions)

    fun parse(json: String): Parsed {
        budget(
            json.length <= MAX_DOCUMENT_CHARS,
            "portfolio",
            "${json.length} characters exceeds MAX_DOCUMENT_CHARS $MAX_DOCUMENT_CHARS",
        )
        val root = obj(
            jsonTree(json),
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
            accountTrees.size.toLong() * range.days <= MAX_ACCOUNT_DAYS,
            "portfolio",
            "${accountTrees.size} accounts x ${range.days} days exceeds MAX_ACCOUNT_DAYS $MAX_ACCOUNT_DAYS",
        )
        val accounts = accountTrees.mapIndexed { i, a -> account(a, "portfolio.accounts[$i]", range) }
        val portfolio = field("portfolio.accounts") { ReplayPortfolio(accounts, seed) }
        return Parsed(portfolio, range, options)
    }

    /** Computes the diff tree of a parsed document; [run]'s seam for a fault-injected diff in tests. */
    fun interface Engine {
        fun diff(revA: ProductRevisionIr, revB: ProductRevisionIr, input: Parsed): Map<String, Any?>
    }

    /** What a surface prints: [text] on stdout / as the MCP text when [ok], else on stderr / with `isError`. */
    data class Rendered(val ok: Boolean, val text: String, val tree: Map<String, Any?>)

    /**
     * Parses [inputJson], runs the canonical [ProductBehaviourDiff] (or [engine]) and renders it for
     * every surface alike. A valid diff is its canonical JSON unchanged. A diff that is not `valid` (a
     * run did not conserve money: an interpreter defect) is never a result: it renders as
     * `{ok:false, error, conservation}`. A malformed document throws [ProductInputException].
     */
    fun run(
        revA: ProductRevisionIr,
        revB: ProductRevisionIr,
        inputJson: String,
        arithmetic: ProductArithmetic,
        engine: Engine? = null,
    ): Rendered {
        val input = parse(inputJson)
        val tree = (
            engine ?: Engine { a, b, i ->
                ProductBehaviourDiff(ProductInterpreter(arithmetic)).diff(a, b, i.portfolio, i.range, i.options).tree
            }
            ).diff(revA, revB, input)
        if (tree["valid"] == true) return Rendered(true, CanonicalJson.write(tree), tree)
        val report = mapOf(
            "ok" to false,
            "error" to "behavioural diff is not valid: a replay did not conserve money (interpreter defect)",
            "conservation" to tree["conservation"],
        )
        return Rendered(false, CanonicalJson.write(report), report)
    }

    private fun account(v: Any?, path: String, range: ReplayRange): ReplayAccount {
        val t = obj(v, path, setOf("id", "initialState", "postings"))
        val state = initialState(t["initialState"], "$path.initialState")
        val postingTrees = list(t["postings"], "$path.postings")
        budget(
            postingTrees.size <= MAX_POSTINGS_PER_ACCOUNT,
            "$path.postings",
            "${postingTrees.size} postings exceeds MAX_POSTINGS_PER_ACCOUNT $MAX_POSTINGS_PER_ACCOUNT",
        )
        val postings = postingTrees.mapIndexed { i, p -> posting(p, "$path.postings[$i]", range) }
        val parsedState = field("$path.initialState") {
            PortfolioFixture.state(state)
        }.also { monetaryState(it, "$path.initialState") }
        // The replay skips every day before the account opens, so an earlier posting would vanish silently.
        postings.forEachIndexed { i, p ->
            if (p.on.isBefore(parsedState.openedOn)) {
                throw ProductInputException(
                    "$path.postings[$i].on: ${p.on} precedes initialState.openedOn ${parsedState.openedOn}",
                )
            }
        }
        return field(path) { ReplayAccount(text(t["id"], "$path.id"), parsedState, postings) }
    }

    private fun posting(v: Any?, path: String, range: ReplayRange): ReplayPosting {
        val t = obj(v, path, setOf("on", "kind", "direction", "amount"))
        val on = date(t["on"], "$path.on")
        // The replay only visits days inside the range; a posting outside it would be dropped silently.
        if (on.isBefore(range.from) || on.isAfter(range.to)) {
            throw ProductInputException("$path.on: $on is outside the range ${range.from}..${range.to}")
        }
        return ReplayPosting(
            on,
            Posting(
                field("$path.kind") { EventKind.valueOf(text(t["kind"], "$path.kind")) },
                field("$path.direction") { PostingDirection.valueOf(text(t["direction"], "$path.direction")) },
                decimal(t["amount"], "$path.amount", nonNegative = true),
            ),
        )
    }

    /**
     * The golden-grammar state, held strict: only its known members (nested ones too), and the
     * members the grammar would otherwise default — `currency`, `balance` — are required.
     */
    private fun initialState(v: Any?, path: String): Map<String, Any?> {
        val t = obj(v, path, STATE_KEYS)
        text(t["currency"], "$path.currency")
        t["maturesOn"]?.let { date(it, "$path.maturesOn") }
        if (t["balance"] == null) throw ProductInputException("$path.balance is required")
        (t["events"] as? List<*>)?.forEachIndexed { i, e ->
            val event = obj(e, "$path.events[$i]", setOf("kind", "at", "amount"))
            boundedMember(event["amount"], "$path.events[$i].amount")
        }
        (t["balanceSamples"] as? List<*>)?.forEachIndexed { i, e ->
            val sample = obj(e, "$path.balanceSamples[$i]", setOf("on", "balance"))
            boundedMember(sample["balance"], "$path.balanceSamples[$i].balance")
        }
        STATE_DECIMALS.forEach { key -> boundedMember(t[key], "$path.$key") }
        (t["parameters"] as? Map<*, *>)?.forEach { (k, value) -> boundedMember(value, "$path.parameters.$k") }
        return t
    }

    // Ahead of the fixture reader's looser bound, so the refusal names the member. Absent stays absent.
    private fun boundedMember(v: Any?, path: String) {
        if (v != null) decimal(v, path)
    }

    private val STATE_DECIMALS = listOf("balance", "accruedInterest", "monthlyTurnover", "aggregatePocketBalance")

    private val STATE_KEYS = setOf(
        "currency", "balance", "accruedInterest", "openedOn", "segment", "monthlyTurnover",
        "aggregatePocketBalance", "events", "balanceSamples", "parameters",
        "maturesOn",
    )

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
            is String -> BigDecimal(shortEnough(v, path))
            is Number -> BigDecimal(v.toString())
            else -> throw ProductInputException("$path must be a decimal string")
        }
    }
    monetary(d, path)
    if (nonNegative && d.signum() < 0) throw ProductInputException("$path must not be negative")
    return d
}

private fun shortEnough(text: String, path: String): String =
    text.takeUnless(IrJson::isTooLong) ?: throw ProductInputException("$path: number out of range")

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

/** The document as a JSON tree; any parse failure, including a number BigDecimal cannot hold, is input. */
private fun jsonTree(json: String): Any? = try {
    IrJson.parse(json)
} catch (e: ProductIrValidationException) {
    throw ProductInputException("portfolio is not valid JSON: ${e.problems.first().message}", e)
} catch (e: NumberFormatException) {
    // `1e99999999999`: an exponent beyond Int is malformed input, not a defect.
    throw ProductInputException("portfolio is not valid JSON: ${e.message ?: "unrepresentable number"}", e)
} catch (e: ArithmeticException) {
    throw ProductInputException("portfolio is not valid JSON: ${e.message ?: "unrepresentable number"}", e)
}
