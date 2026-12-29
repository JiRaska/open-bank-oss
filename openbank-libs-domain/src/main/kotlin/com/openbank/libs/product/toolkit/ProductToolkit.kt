// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.product.toolkit

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.product.ir.AccountEvent
import com.openbank.libs.product.ir.BalanceSample
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.InstructionCanonical
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.LoanDue
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.ProductArithmetic
import com.openbank.libs.product.ir.ProductClock
import com.openbank.libs.product.ir.ProductEvent
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import com.openbank.libs.product.ir.ProductStateTransition
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The one implementation behind every Product as Code authoring surface (ADR-0352 §11, §12): the
 * `obp` CLI and the agent-service MCP product tools call exactly these functions, so the two cannot
 * drift — the `product-ir-authoring-parity` gate compares their bytes.
 *
 * Every function is pure (no I/O, no clock, no network) and returns a tree; every surface prints it
 * with [CanonicalJson.write], so the bytes are deterministic and identical across surfaces. Nothing here signs, approves or publishes: the identity-bound signature
 * belongs to the catalog publish path (ADR-0352 §4) and publishing to a human (ADR-0259), so neither
 * capability is reachable through this facade.
 */
object ProductToolkit {

    /** Schema, run-limits and `ruleId` uniqueness: the parser's whole validation, reported as data. */
    fun lint(irJson: String): Map<String, Any?> = try {
        val rev = ProductIrParser.parse(irJson)
        lintOk(rev)
    } catch (e: ProductIrValidationException) {
        problems(e)
    }

    /** The one failure report for an invalid IR document, on every surface. */
    fun problems(e: ProductIrValidationException): Map<String, Any?> =
        mapOf("ok" to false, "problems" to e.problems.map { mapOf("path" to it.path, "message" to it.message) })

    /** The lint report of an already-parsed (so already valid) revision. */
    fun lintOk(rev: ProductRevisionIr): Map<String, Any?> = mapOf(
        "ok" to true,
        "productCode" to rev.productCode,
        "irVersion" to rev.irVersion,
        "revisionHash" to rev.revisionHash,
        "ruleIds" to ruleIdPaths(rev).size,
    )

    /** Canonical IR bytes and their hash. Throws [ProductIrValidationException] for an invalid document. */
    fun compile(irJson: String): Compiled = compile(ProductIrParser.parse(irJson))

    fun compile(rev: ProductRevisionIr): Compiled = Compiled(ProductIrCanonical.canonicalJson(rev), rev.revisionHash)

    /** The canonical IR and its hash. [canonicalJson] is the exact byte sequence [revisionHash] covers. */
    data class Compiled(val canonicalJson: String, val revisionHash: String) {
        fun tree(): Map<String, Any?> =
            mapOf("ok" to true, "revisionHash" to revisionHash, "ir" to IrJson.parse(canonicalJson))
    }

    /**
     * Replays a portfolio fixture under [rev] through the one pure interpreter and returns every
     * instruction in canonical form. Fixture: `{"zone", "accounts": [{"id", "state", "steps"}]}` —
     * the golden scenario's state and step grammar without `expected`. Steps outside `[from, to)` are
     * skipped (state still carries forward only through evaluated steps).
     */
    fun simulate(
        rev: ProductRevisionIr,
        portfolioJson: String,
        arithmetic: ProductArithmetic,
        from: Instant? = null,
        to: Instant? = null,
    ): Map<String, Any?> {
        // Parse the whole fixture first, so a malformed input is a ProductInputException and anything
        // thrown below comes from evaluation — a defect, never reported as bad input. The one input check
        // that needs evaluation is the posting-hook balance contract (requirePostingContract), which also
        // throws ProductInputException.
        val portfolio = PortfolioFixture.parse(portfolioJson)
        val interpreter = ProductInterpreter(arithmetic)
        val replayed = portfolio.accounts.map { account ->
            var state = account.state
            // The posting a postPosting step may describe: the one the step before accepted on prePosting.
            var accepted: Posting? = null
            val steps = account.steps.filter { PortfolioReplay.inWindow(it.at, from, to) }.map { step ->
                PortfolioReplay.requirePostingContract(account.id, step, accepted)
                val clock = ProductClock(step.at, portfolio.zone)
                val out = interpreter.evaluate(rev, state, step.event, clock)
                state = PortfolioReplay.advance(state, out, step.event, clock.today())
                accepted = PortfolioReplay.acceptedPosting(step.event, out)
                mapOf("at" to step.at.toString(), "instructions" to out.map { InstructionCanonical.tree(it) })
            }
            mapOf("account" to account.id, "steps" to steps)
        }
        return mapOf(
            "ok" to true,
            "productCode" to rev.productCode,
            "revisionHash" to rev.revisionHash,
            "from" to from?.toString(),
            "to" to to?.toString(),
            "accounts" to replayed,
        )
    }

    /** `ruleId` -> its JSON-pointer path in the canonical IR, plus a DSL location when [sourceOf] knows one. */
    fun explainRule(
        rev: ProductRevisionIr,
        ruleId: String,
        sourceOf: (String) -> String? = { null },
    ): Map<String, Any?> {
        val path = ruleIdPaths(rev)[ruleId]
            ?: return mapOf("ok" to false, "ruleId" to ruleId, "message" to "revision declares no such ruleId")
        return mapOf(
            "ok" to true,
            "productCode" to rev.productCode,
            "revisionHash" to rev.revisionHash,
            "ruleId" to ruleId,
            "irPath" to path,
            "source" to sourceOf(ruleId),
        )
    }

    /** Explains one emitted instruction: its `ruleId` (as [explainRule]) and whether it came from [rev]. */
    fun explainInstruction(
        rev: ProductRevisionIr,
        instructionJson: String,
        sourceOf: (String) -> String? = { null },
    ): Map<String, Any?> {
        val instruction = PortfolioFixture.instruction(instructionJson)
        val kind = instruction["type"]
        if (kind != null && kind !is String) throw ProductInputException("instruction type must be a string")
        val ruleId = instruction["ruleId"] as? String
            ?: return mapOf("ok" to false, "message" to "instruction carries no ruleId")
        val hash = instruction["revisionHash"] as? String
        if (hash != null && hash != rev.revisionHash) {
            return mapOf(
                "ok" to false,
                "ruleId" to ruleId,
                "message" to "instruction was emitted by revision $hash, not ${rev.revisionHash}",
            )
        }
        return explainRule(rev, ruleId, sourceOf) + ("instructionKind" to kind)
    }

    /**
     * What `propose` would send: a DRAFT revision on the catalog v2 API carrying [rev] as its
     * behaviour. A plan only — the caller decides whether to execute it, and no plan ever publishes.
     */
    fun proposalPlan(rev: ProductRevisionIr, offeringId: String, schemaRef: Map<String, Any?>): Map<String, Any?> {
        require(UUID_PATTERN.matches(offeringId)) { "offeringId must be a UUID" }
        return mapOf(
            "ok" to true,
            "action" to "create-draft-revision",
            "method" to "POST",
            "path" to "/api/v2/offerings/$offeringId/revisions",
            "publishes" to false,
            "revisionHash" to rev.revisionHash,
            "body" to mapOf(
                "schemaRef" to schemaRef,
                "name" to mapOf("en" to rev.productCode),
                "attributes" to emptyMap<String, Any?>(),
                "behaviour" to IrJson.parse(ProductIrCanonical.canonicalJson(rev)),
            ),
        )
    }

    /** Every `ruleId` in the canonical IR tree, keyed to its JSON pointer (RFC 6901). */
    fun ruleIdPaths(rev: ProductRevisionIr): Map<String, String> {
        val out = sortedMapOf<String, String>()
        fun walk(node: Any?, path: String) {
            when (node) {
                is Map<*, *> -> {
                    (node["ruleId"] as? String)?.let { out.putIfAbsent(it, path.ifEmpty { "/" }) }
                    node.forEach { (k, v) -> walk(v, "$path/${(k as String).replace("~", "~0").replace("/", "~1")}") }
                }
                is List<*> -> node.forEachIndexed { i, v -> walk(v, "$path/$i") }
                else -> Unit
            }
        }
        walk(ProductIrCanonical.tree(rev), "")
        return out
    }

    private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
}

/**
 * A user-supplied input (portfolio fixture, instruction) is missing a field, has the wrong JSON type
 * or is not JSON at all. Distinct from [ProductIrValidationException] (the revision is invalid) and
 * from anything thrown during evaluation (a defect), so every surface can tell the three apart.
 */
class ProductInputException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** The portfolio-fixture grammar: the golden scenario's state and step shape. */
internal object PortfolioFixture {

    data class Step(val at: Instant, val event: ProductEvent)

    data class Account(val id: Any?, val state: ProductState, val steps: List<Step>)

    data class Portfolio(val zone: ZoneId, val accounts: List<Account>)

    /** The whole fixture, or a [ProductInputException] naming what is wrong — never a partial parse. */
    fun parse(portfolioJson: String): Portfolio = input("portfolio") {
        val root = obj(json(portfolioJson, "portfolio"), "portfolio")
        Portfolio(
            ZoneId.of(root["zone"] as? String ?: "UTC"),
            list(root["accounts"]).map { obj(it, "account") }.map { account ->
                Account(
                    account["id"]?.let { it as? String ?: throw ProductInputException("account id must be a string") },
                    state(obj(account["state"], "state")),
                    list(account["steps"]).map { obj(it, "step") }.map {
                        Step(Instant.parse(it.getValue("at") as String), event(it))
                    },
                )
            },
        )
    }

    /** One parsed instruction object, or a [ProductInputException]. */
    fun instruction(text: String): Map<String, Any?> =
        input("instruction") { obj(json(text, "instruction"), "instruction") }

    /** Maps any failure while READING a user input to [ProductInputException]; Errors propagate. */
    private fun <T> input(what: String, parse: () -> T): T = runCatching(parse).getOrElse { e ->
        when (e) {
            is ProductInputException -> throw e
            is Error -> throw e
            else -> throw ProductInputException("$what: ${e.message ?: e::class.simpleName}", e)
        }
    }

    /**
     * Parses a non-IR JSON argument. A syntax error is an argument error ([IllegalArgumentException]),
     * not an invalid revision, so it never reads as a [ProductIrValidationException] about the IR.
     */
    private fun json(text: String, what: String): Any? = try {
        IrJson.parse(text)
    } catch (e: ProductIrValidationException) {
        throw ProductInputException("$what is not valid JSON: ${e.problems.first().message}", e)
    }

    @Suppress("UNCHECKED_CAST")
    private fun obj(v: Any?, what: String): Map<String, Any?> =
        v as? Map<String, Any?> ?: throw ProductInputException("$what must be a JSON object")

    private fun list(v: Any?): List<Any?> = v as? List<Any?> ?: emptyList()

    private fun dec(v: Any?): BigDecimal {
        val d = when (v) {
            is BigDecimal -> v
            is String -> IrJson.boundedDecimal(v)
            null -> BigDecimal.ZERO
            else -> throw IllegalArgumentException("not a decimal: $v")
        }
        require(!IrJson.isOutOfRange(d)) { "number out of range" }
        return d
    }

    /** Every component must be stated: an omitted or misspelled one is not "nothing owed". */
    private fun loanDue(v: Any): LoanDue {
        val t = requireNotNull(v as? Map<*, *>) { "loanDue must be an object" }
        require(t.keys == setOf("fees", "penalty", "interest", "principal") && t.values.none { it == null }) {
            "loanDue needs exactly fees, penalty, interest and principal, got ${t.keys}"
        }
        return LoanDue(dec(t["fees"]), dec(t["penalty"]), dec(t["interest"]), dec(t["principal"]))
    }

    fun state(t: Map<String, Any?>): ProductState = ProductState(
        currency = t.getValue("currency") as String,
        balance = dec(t["balance"]),
        accruedInterest = dec(t["accruedInterest"]),
        openedOn = LocalDate.parse(t.getValue("openedOn") as String),
        segment = t["segment"] as? String,
        monthlyTurnover = t["monthlyTurnover"]?.let { dec(it) },
        aggregatePocketBalance = t["aggregatePocketBalance"]?.let { dec(it) },
        events = list(t["events"]).map { obj(it, "event") }.map {
            AccountEvent(
                EventKind.valueOf(it.getValue("kind") as String),
                LocalDate.parse(it.getValue("at") as String),
                dec(it["amount"]),
            )
        },
        balanceSamples = list(t["balanceSamples"]).map { obj(it, "balanceSample") }.map {
            BalanceSample(LocalDate.parse(it.getValue("on") as String), dec(it["balance"]))
        },
        parameters = (t["parameters"] as? Map<*, *> ?: emptyMap<String, Any?>())
            .entries.associate { (k, v) -> k as String to dec(v) },
        loanDue = t["loanDue"]?.let { loanDue(it) },
        maturesOn = t["maturesOn"]?.let { LocalDate.parse(it as String) },
    )

    private fun event(t: Map<String, Any?>): ProductEvent {
        val hook = ProductIrParser.HOOK_KEYS[t["hook"]]
            ?: throw IllegalArgumentException("unknown hook '${t["hook"]}'")
        val posting = (t["posting"] as? Map<*, *>)?.let {
            Posting(
                EventKind.valueOf(it["kind"] as String),
                PostingDirection.valueOf(it["direction"] as String),
                dec(it["amount"]),
            )
        }
        return ProductEvent(
            hook = hook,
            tag = t["tag"] as? String,
            posting = posting,
            parameter = t["parameter"] as? String,
            newValue = t["newValue"]?.let { dec(it) },
        )
    }
}

/** The replay step between fixture steps: the window filter and the shared state transition. */
internal object PortfolioReplay {

    fun inWindow(at: Instant, from: Instant?, to: Instant?): Boolean =
        (from == null || !at.isBefore(from)) && (to == null || at.isBefore(to))

    /**
     * The balance contract on `ProductState`: on `postPosting` the state already includes the customer
     * posting. Here a `prePosting` step applies an accepted posting to the state (see [advance]), so a
     * `postPosting` step that carries a posting is only consistent when the step evaluated just before it
     * was that posting's accepted `prePosting`. Anything else — a lone `postPosting`, one after a rejected
     * or different posting, or one whose `prePosting` fell outside the window — would evaluate a
     * post-posting hook against a pre-posting balance, so it is refused as input, never evaluated.
     */
    fun requirePostingContract(accountId: Any?, step: PortfolioFixture.Step, accepted: Posting?) {
        val posting = step.event.posting
        if (step.event.hook != Hook.POST_POSTING || posting == null) return
        if (accepted != posting) {
            throw ProductInputException(
                "account '$accountId' step at ${step.at}: a postPosting step with a posting must directly follow " +
                    "the accepted prePosting step of the same posting (the state on postPosting includes it)",
            )
        }
    }

    /** The posting [event] accepted: a `prePosting` posting not rejected, else none. */
    fun acceptedPosting(event: ProductEvent, out: List<Instruction>): Posting? =
        event.posting?.takeIf { event.hook == Hook.PRE_POSTING && out.none { it is Instruction.Reject } }

    fun advance(state: ProductState, out: List<Instruction>, event: ProductEvent, today: LocalDate): ProductState {
        var next = ProductStateTransition.apply(state, out, today)
        val posting = event.posting
        val rejected = out.any { it is Instruction.Reject }
        if (posting != null && event.hook == Hook.PRE_POSTING && !rejected) {
            next = ProductStateTransition.applyAccepted(next, posting, out, today)
        }
        return next
    }
}
