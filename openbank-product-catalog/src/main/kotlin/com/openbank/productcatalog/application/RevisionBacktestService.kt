// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.libs.audit.CanonicalJson
import com.openbank.libs.domain.error.RateLimitExceeded
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.InstructionCanonical
import com.openbank.libs.product.ir.ProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrValidationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.replay.DiffOptions
import com.openbank.libs.product.replay.ProductBehaviourDiff
import com.openbank.libs.product.replay.ProductReplay
import com.openbank.libs.product.replay.ReplayListener
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayRange
import com.openbank.libs.product.toolkit.ProductToolkit
import com.openbank.libs.product.toolkit.RecordedPortfolio
import com.openbank.productcatalog.domain.catalog.ProductRevision
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One backtest request, already decoded from the wire; [portfolioJson] is the recorded-history fixture text. */
data class BacktestCommand(
    val offeringId: UUID,
    val revisionId: UUID,
    val baselineRevisionId: UUID?,
    val from: LocalDate,
    val to: LocalDate,
    val materialityThreshold: BigDecimal?,
    val portfolioJson: String,
)

/**
 * One explain request: replay [accountId] of the recorded portfolio under one revision and report every
 * instruction it emitted together with the rule that emitted it.
 */
data class ExplainCommand(
    val offeringId: UUID,
    val revisionId: UUID,
    val accountId: String,
    val from: LocalDate,
    val to: LocalDate,
    val portfolioJson: String,
)

/**
 * Every replay permit (backtest or explain) is in use; the caller retries later. Rendered by libs-runtime's
 * `DomainExceptionMapper` (#526): 429 with `Retry-After`, and the legacy `error` member the wire has
 * always carried.
 */
class BacktestBusyException :
    RateLimitExceeded(
        clientMessage = "backtest capacity exhausted",
        retryAfter = Duration.ofSeconds(RETRY_AFTER_SECONDS),
    ) {
    override val legacyError: String get() = "TOO_MANY_REQUESTS"

    companion object {
        const val RETRY_AFTER_SECONDS: Long = 5
    }
}

/**
 * The repricing backtest (ADR-0352 §11.4, phase 4): replays a recorded portfolio under the baseline
 * revision (A — by default the offering's published revision effective now) and under the candidate revision
 * (B — normally the draft awaiting approval) and returns the canonical `behaviour-diff.v1` tree, the
 * same bytes `obp diff --behavioural` prints for the same inputs.
 *
 * Read-only: it stores, signs and publishes nothing, and the only account data it sees is what the
 * caller sends. The replay is CPU-bound, so it runs off the event loop, after both revisions are loaded.
 */
@ApplicationScoped
class RevisionBacktestService(
    private val catalog: GenericCatalogService,
    private val clock: Clock,
    arithmetic: ProductArithmetic,
) {

    private val diff = ProductBehaviourDiff(ProductInterpreter(arithmetic))

    private val replay = ProductReplay(ProductInterpreter(arithmetic))

    /** At most [MAX_CONCURRENT] replays at once per replica; a request beyond that is refused, never queued. */
    private val permits = Semaphore(MAX_CONCURRENT)

    /** The replay itself. A seam for tests that must hold a permit; production never replaces it. */
    fun interface Engine {
        fun run(
            irA: ProductRevisionIr,
            irB: ProductRevisionIr,
            input: RecordedPortfolio.Parsed,
            options: DiffOptions,
            listener: ReplayListener,
        ): String
    }

    internal var engine: Engine = Engine { a, b, input, options, listener ->
        diff.diff(a, b, input.portfolio, input.range, options, listener).canonicalJson
    }

    /** The explain replay. A seam for tests that must hold a permit; production never replaces it. */
    fun interface ExplainEngine {
        fun run(ir: ProductRevisionIr, portfolio: ReplayPortfolio, range: ReplayRange, listener: ReplayListener)
    }

    internal var explainEngine: ExplainEngine = ExplainEngine { ir, portfolio, range, listener ->
        replay.run(ir, portfolio, range, listener)
    }

    /** Free permits right now; for tests asserting that a failed run gave its permit back. */
    internal val availablePermits: Int get() = permits.availablePermits

    /** Throws [BacktestBusyException] when every permit is in use. */
    suspend fun backtest(command: BacktestCommand): String {
        val candidate = revisionOf(command.offeringId, command.revisionId)
        val baseline = command.baselineRevisionId
            ?.let { revisionOf(command.offeringId, it) }
            ?: catalog.findPublished(command.offeringId, Instant.now(clock))
        val irA = irOf(baseline, "baseline")
        val irB = irOf(candidate, "candidate")
        val options = command.materialityThreshold?.let(::DiffOptions) ?: DiffOptions()
        if (!permits.tryAcquire()) throw BacktestBusyException()
        try {
            return withContext(Dispatchers.Default) {
                // Parse and replay both run here, off the event loop: each is proportional to the input.
                val parsed = RecordedPortfolio.parse(command.portfolioJson, command.from, command.to, LIMITS)
                val job = coroutineContext.job
                val checkpoint = object : ReplayListener {
                    override fun onDayEnd(on: LocalDate) = job.ensureActive()
                }
                engine.run(irA, irB, parsed, options, checkpoint)
            }
        } finally {
            permits.release()
        }
    }

    /**
     * ADR-0352 phase 5 per-rule explain: replays one account of a recorded history under one revision
     * through the same pure interpreter production runs, and returns the canonical
     * `openbank.product-explain.v1` trace — every emitted instruction, the `ruleId` that emitted it and
     * that rule's JSON pointer in the revision's canonical IR. Nothing is interpreted outside the
     * interpreter: the caller (Studio) only renders this document. Shares the backtest's permits.
     */
    suspend fun explain(command: ExplainCommand): String {
        val revision = revisionOf(command.offeringId, command.revisionId)
        val ir = irOf(revision, "explained")
        if (!permits.tryAcquire()) throw BacktestBusyException()
        try {
            return withContext(Dispatchers.Default) {
                val parsed = RecordedPortfolio.parse(command.portfolioJson, command.from, command.to, LIMITS)
                val account = parsed.portfolio.accounts.firstOrNull { it.id == command.accountId }
                    ?: throw IllegalArgumentException("portfolio holds no account '${command.accountId}'")
                val paths = ProductToolkit.ruleIdPaths(ir)
                val job = coroutineContext.job
                val trace = mutableListOf<Map<String, Any?>>()
                val fired = sortedMapOf<String, String?>()
                val listener = object : ReplayListener {
                    override fun onInstructions(
                        accountId: String,
                        on: LocalDate,
                        currency: String,
                        instructions: List<Instruction>,
                    ) {
                        if (instructions.isEmpty()) return
                        trace += mapOf(
                            "on" to on.toString(),
                            "instructions" to instructions.map { i ->
                                fired[i.ruleId] = paths[i.ruleId]
                                InstructionCanonical.tree(i) + ("irPath" to paths[i.ruleId])
                            },
                        )
                    }

                    override fun onDayEnd(on: LocalDate) = job.ensureActive()
                }
                explainEngine.run(ir, parsed.portfolio.copy(accounts = listOf(account)), parsed.range, listener)
                CanonicalJson.write(
                    mapOf(
                        "schema" to EXPLAIN_SCHEMA,
                        "productCode" to ir.productCode,
                        "revisionHash" to ir.revisionHash,
                        "accountId" to account.id,
                        "from" to command.from.toString(),
                        "to" to command.to.toString(),
                        "trace" to trace,
                        "rules" to fired,
                    ),
                )
            }
        } finally {
            permits.release()
        }
    }

    private suspend fun revisionOf(offeringId: UUID, revisionId: UUID): ProductRevision {
        val revision = catalog.findRevision(revisionId)
        // Another offering's revision is reported exactly like a missing one: no cross-offering probe.
        if (revision.offeringId != offeringId) {
            throw CatalogNotFoundException("revision $revisionId not found")
        }
        return revision
    }

    /**
     * A stored revision's IR was validated on write, so failing to parse it now is a catalog-side
     * state problem (409), never a fault in the caller's request (400).
     */
    private fun irOf(revision: ProductRevision, role: String): ProductRevisionIr {
        val ir = try {
            catalog.parseBehaviour(revision.content)
        } catch (e: ProductIrValidationException) {
            throw CatalogConflictException("$role revision ${revision.id} carries IR that no longer parses", e)
        }
        return ir ?: throw CatalogConflictException("$role revision ${revision.id} carries no product IR to replay")
    }

    companion object {
        /**
         * Request budget. Same order as the agent-side diff tool: ten years of days, and a total of
         * account-days that keeps one request to seconds of CPU on one core.
         */
        const val MAX_CONCURRENT: Int = 2

        const val EXPLAIN_SCHEMA: String = "openbank.product-explain.v1"

        val LIMITS = RecordedPortfolio.Limits(
            maxAccounts = 1_000,
            maxRangeDays = 3_660,
            maxAccountDays = 200_000,
            maxPostingsPerAccount = 1_000,
        )
    }
}
