// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.application.usecase

import com.openbank.billing.application.port.out.ProductShadowQueuePort
import com.openbank.billing.application.port.out.QueuedShadowInput
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

/**
 * The billing shadow comparator (ADR-0352 §6, phase 3): drains the queue of legacy fee decisions,
 * re-decides each with the product IR of the account's pinned revision, and records agreement per
 * `ruleId`. It decides nothing and posts nothing: billing's legacy path stays the only decision path
 * until the divergence counter has been zero for a full cadence (ADR-0352 §9) and a flag flips.
 *
 * Trust: the IR is used only after [PinnedRevisionLoader] has verified the publish-path signature over
 * its canonical hash. With verification switched off ([verifier] null) nothing is compared, and that is
 * counted as its own reason, never as agreement.
 */
class ProductShadowService(
    private val queue: ProductShadowQueuePort,
    private val resolver: VerifiedRevisionResolver,
    private val comparator: FeeShadowComparator,
    private val recorder: ProductShadowRecorder,
    private val meters: MeterRegistry? = null,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** Facts billing has no read port for; the same set `decision-mode: ir` refuses on. */
    private val unsuppliedFacts: Set<String> = BILLING_UNSUPPLIED_FACTS,
) {
    private val log = org.jboss.logging.Logger.getLogger(ProductShadowService::class.java)

    init {
        // Every series an alert reads must be 0, not absent, until its first event.
        recorder.registerEagerly(
            ShadowNotComparable.NO_IR,
            ShadowNotComparable.REVISION_UNAVAILABLE,
            ShadowNotComparable.VERIFICATION_DISABLED,
            ShadowNotComparable.VERIFICATION_FAILED,
            ShadowNotComparable.VERIFIER_UNAVAILABLE,
            ShadowNotComparable.RULE_UNMAPPED,
            ShadowNotComparable.INPUT_UNKNOWN,
            ShadowNotComparable.IR_EVALUATION_FAILED,
            ShadowNotComparable.IR_FACT_UNSUPPORTED,
        )
        recorder.registerLosses(
            RETRIED_OUTCOMES.map { "$it$EXHAUSTED_SUFFIX" } + CLAIM_EXHAUSTED + FACTS_EXPIRED +
                ProductShadowRecorder.CAUSE_PERSIST_FAILED + ProductShadowRecorder.CAUSE_LOST_LEASE,
        )
    }

    /**
     * Erases the facts of up to [limit] inputs older than [maxAge] and returns how many. The queue answers after
     * its commit, so a loss is recorded only for inputs that really are closed without a verdict.
     */
    suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int): Int {
        val erased = queue.eraseExpiredFacts(maxAge, limit)
        if (erased.unfinished > 0) recorder.evidenceLost(FACTS_EXPIRED)
        return erased.rows
    }

    /** Processes one batch; returns how many inputs were claimed. */
    suspend fun runOnce(limit: Int): Int {
        val batch = queue.claim(limit)
        for (item in batch) {
            val outcome = if (item.attempts >= maxAttempts) {
                // Reclaimed after an expired lease too often: it keeps losing its worker. Terminal.
                Outcome.Done(CLAIM_EXHAUSTED)
            } else {
                when (renew(item)) {
                    // Another claim holds the row now: process nothing, write nothing, emit nothing.
                    false -> continue
                    true -> processGuarded(item)
                    null -> Outcome.Retry(TRANSIENT_FAILURE)
                }
            }
            settle(item, outcome)
        }
        return batch.size
    }

    private sealed interface Outcome {
        val label: String

        /** The item's metrics, run only once its row is written. */
        val emit: List<() -> Unit>

        /** [compared] is true when the IR re-decided the input, so its frozen facts are no longer needed. */
        data class Done(
            override val label: String,
            val compared: Boolean = false,
            override val emit: List<() -> Unit> = emptyList(),
        ) : Outcome
        data class Retry(override val label: String, override val emit: List<() -> Unit> = emptyList()) : Outcome
    }

    /**
     * Renews the lease before an item is processed: true = still ours, false = another claim took the row
     * over, null = the renewal itself failed (logged; the item is retried).
     */
    private suspend fun renew(item: QueuedShadowInput): Boolean? = runCatching { queue.touch(item) }
        .fold(
            onSuccess = { held ->
                if (!held) count(LOST_LEASE, ProductShadowRecorder.CAUSE_LOST_LEASE)
                held
            },
            onFailure = { e ->
                if (e is CancellationException || e is Error) throw e
                log.warnf("product shadow: lease renewal of %s failed (%s)", item.id, e.javaClass.simpleName)
                null
            },
        )

    /**
     * Writes the row and only then emits the item's metrics. A write another claim has overtaken emits
     * nothing and counts [LOST_LEASE]. A failed write is logged and counted, not thrown: the row stays
     * CLAIMED and its next claim, after the lease, counts the attempt.
     */
    private suspend fun settle(item: QueuedShadowInput, outcome: Outcome) {
        runCatching {
            when (outcome) {
                is Outcome.Done -> complete(item, outcome)
                is Outcome.Retry -> if (item.attempts + 1 >= maxAttempts) {
                    complete(item, Outcome.Done("${outcome.label}$EXHAUSTED_SUFFIX"))
                } else {
                    queue.retryLater(item, outcome.label)
                }
            }
        }.onSuccess { written ->
            if (written) {
                outcome.emit.forEach { it() }
            } else {
                count(LOST_LEASE, ProductShadowRecorder.CAUSE_LOST_LEASE)
            }
        }.onFailure { e ->
            if (e is CancellationException || e is Error) throw e
            log.warnf("product shadow: queue row %s not written (%s)", item.id, e.javaClass.simpleName)
            count(PERSIST_FAILED, ProductShadowRecorder.CAUSE_PERSIST_FAILED)
        }
    }

    private suspend fun complete(item: QueuedShadowInput, done: Outcome.Done): Boolean {
        val written = queue.complete(item, done.label, done.compared)
        if (written) {
            meters?.let {
                Counter.builder(COMPLETED).tag(TAG_CONSUMER, CONSUMER).tag("outcome", done.label)
                    .register(it).increment()
            }
            if (done.label.endsWith(EXHAUSTED_SUFFIX)) recorder.evidenceLost(done.label)
        }
        return written
    }

    /**
     * One item's failure is that item's outcome, never the batch's. Only [ProductEvaluationException] is a
     * verdict on the IR and final. Anything else (a database failover, a pool timeout) says nothing about the
     * IR: the item is retried and the attempt counted, so an outage cannot destroy switch evidence.
     * Cancellation and JVM errors still propagate.
     */
    private suspend fun processGuarded(item: QueuedShadowInput): Outcome = runCatching { process(item) }
        .getOrElse { e ->
            if (e is CancellationException || e is Error) throw e
            if (e is ProductEvaluationException) {
                log.warnf("product shadow: input %s not evaluable: %s", item.id, e.message)
                notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
            } else {
                log.warnf("product shadow: input %s failed (%s); retried", item.id, e.javaClass.simpleName)
                Outcome.Retry(TRANSIENT_FAILURE)
            }
        }

    private suspend fun process(item: QueuedShadowInput): Outcome {
        val input = item.input ?: return notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
        val revision = when (val resolved = resolver.resolve(input)) {
            is VerifiedRevisionResolver.Resolution.Refused -> return notComparable(resolved.reason, resolved.retry)
            is VerifiedRevisionResolver.Resolution.Loaded -> resolved.revision
        }
        // Mirror the `ir` decision path's up-front refusal: a revision reading a fact billing never supplies
        // would be refused there, so in shadow it is counted as its own reason rather than as input_unknown.
        val unsupported = revision.billingFacts().intersect(unsuppliedFacts)
        if (unsupported.isNotEmpty()) {
            log.warnf("product shadow: %s reads facts billing never supplies %s", revision.productCode, unsupported)
            return notComparable(ShadowNotComparable.IR_FACT_UNSUPPORTED)
        }
        val results = try {
            comparator.compare(revision, input)
        } catch (e: ProductEvaluationException) {
            log.warnf("product shadow: IR of %s not evaluable: %s", revision.productCode, e.message)
            return notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
        }
        // The facts are shared by every fee: a partial comparison must preserve what unresolved
        // fees still need. An empty result did not re-decide any fee either.
        val fullyCompared = results.isNotEmpty() && results.all { it is FeeShadowResult.Compared }
        val emit = ArrayList<() -> Unit>()
        val label = record(revision.productCode, results, emit)
        return Outcome.Done(label, fullyCompared, emit)
    }

    /** Adds every result's counter to [emit] and returns the input's overall outcome. */
    private fun record(productCode: String, results: List<FeeShadowResult>, emit: MutableList<() -> Unit>): String {
        var diverged = false
        var unmapped = false
        var unknownInput = false
        for (r in results) {
            when (r) {
                is FeeShadowResult.Compared -> {
                    emit += { recorder.compared(productCode, r.ruleId, r.diverged) }
                    diverged = diverged || r.diverged
                }
                is FeeShadowResult.UnknownInput -> {
                    emit += { recorder.notComparable(ShadowNotComparable.INPUT_UNKNOWN) }
                    unknownInput = true
                }
                is FeeShadowResult.Unmapped -> {
                    emit += { recorder.notComparable(ShadowNotComparable.RULE_UNMAPPED) }
                    unmapped = true
                }
            }
        }
        return when {
            diverged -> "DIVERGED"
            unmapped -> "RULE_UNMAPPED"
            unknownInput -> "INPUT_UNKNOWN"
            results.isEmpty() -> {
                // Neither side has a fee: nothing was compared, which must not read as agreement.
                emit += { meters.countNothingToCompare() }
                NO_FEES
            }
            else -> "AGREED"
        }
    }

    private fun notComparable(reason: ShadowNotComparable, retry: Boolean = false): Outcome {
        val emit = listOf { recorder.notComparable(reason) }
        return if (retry) Outcome.Retry(reason.name, emit) else Outcome.Done(reason.name, emit = emit)
    }

    private fun count(name: String, lossCause: String) {
        meters?.let { Counter.builder(name).tag(TAG_CONSUMER, CONSUMER).register(it).increment() }
        recorder.evidenceLost(lossCause)
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 12
        const val NO_FEES = "NO_FEES"
        const val NOTHING_TO_COMPARE = "openbank_billing_product_shadow_nothing_to_compare_total"

        /** A failure that says nothing about the IR; stored on the row, retried up to the attempt cap. */
        const val TRANSIENT_FAILURE = "TRANSIENT_FAILURE"

        /** Every attempt was used up by claims whose worker never wrote the row. */
        const val CLAIM_EXHAUSTED = "CLAIM_EXHAUSTED"
        const val EXHAUSTED_SUFFIX = "_EXHAUSTED"

        /** The input's facts reached their retention age before it was compared. */
        const val FACTS_EXPIRED = "FACTS_EXPIRED"

        /** Every outcome that is retried, so each can also end with [EXHAUSTED_SUFFIX]. */
        private val RETRIED_OUTCOMES = listOf(
            ShadowNotComparable.REVISION_UNAVAILABLE.name,
            ShadowNotComparable.VERIFIER_UNAVAILABLE.name,
            ShadowNotComparable.VERIFICATION_FAILED.name,
            TRANSIENT_FAILURE,
        )

        /** One increment per terminal queue row, by outcome. */
        const val COMPLETED = "openbank_product_shadow_completed_total"

        /** A queue row that could not be written; the lease offers it again. */
        const val PERSIST_FAILED = "openbank_product_shadow_persist_failed_total"

        /** An item whose claim another worker took over: this one wrote nothing. */
        const val LOST_LEASE = "openbank_product_shadow_lost_lease_total"
        private const val TAG_CONSUMER = "consumer"
        private const val CONSUMER = "billing"
    }
}

private fun MeterRegistry?.countNothingToCompare() {
    this?.let {
        Counter.builder(ProductShadowService.NOTHING_TO_COMPARE)
            .description("Shadow inputs with no fee on either side, so nothing compared (ADR-0352)")
            .register(it).increment()
    }
}
