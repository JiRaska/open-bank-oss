// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.ProductShadowQueuePort
import com.openbank.interest.application.port.out.QueuedShadowInput
import com.openbank.interest.application.port.out.ShadowCompletion
import com.openbank.interest.application.port.out.ShadowLegacySourcePort
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import org.jboss.logging.Logger

/** The collaborators [ProductShadowService] reads from; grouped so the constructor stays under detekt's limit. */
data class ProductShadowSources(val queue: ProductShadowQueuePort, val legacy: ShadowLegacySourcePort)

/**
 * The interest shadow comparator (ADR-0352 §6, §10, phase 3): enqueues committed accruals and
 * capitalisations, re-decides each with the product IR of the account's pinned revision, and records
 * agreement per `ruleId` through the shared [ProductShadowRecorder]. It decides nothing and posts
 * nothing: `InterestService` stays the only decision path until divergence has been zero for a full
 * cadence of every rule (one month, for monthly capitalisation, ADR-0352 §9) and a flag flips.
 *
 * Trust: the IR is used only after [PinnedRevisionLoader] has verified the publish-path signature over
 * its canonical hash ([VerifiedRevisionResolver]). With verification switched off nothing is compared, and that is
 * counted as its own reason, never as agreement.
 */
class ProductShadowService(
    private val sources: ProductShadowSources,
    private val resolver: VerifiedRevisionResolver,
    private val comparator: InterestShadowComparator,
    private val recorder: ProductShadowRecorder,
    private val meters: MeterRegistry? = null,
) {
    private val log = Logger.getLogger(ProductShadowService::class.java)

    init {
        // Every series an alert reads must be 0, not absent, until its first event.
        recorder.registerEagerly(
            ShadowNotComparable.NO_IR,
            ShadowNotComparable.REVISION_UNAVAILABLE,
            ShadowNotComparable.VERIFICATION_DISABLED,
            ShadowNotComparable.VERIFICATION_FAILED,
            ShadowNotComparable.VERIFIER_UNAVAILABLE,
            ShadowNotComparable.RULE_UNMAPPED,
            ShadowNotComparable.IR_EVALUATION_FAILED,
        )
        recorder.registerLosses(
            RETRIED_OUTCOMES.map { "$it$EXHAUSTED_SUFFIX" } + CLAIM_EXHAUSTED +
                ProductShadowRecorder.CAUSE_PERSIST_FAILED + ProductShadowRecorder.CAUSE_LOST_LEASE,
        )
    }

    /** Enqueues newly committed legacy rows; each is counted as a queued input. */
    suspend fun intake(lookbackDays: Long, limit: Int): Int {
        val n = sources.queue.intake(lookbackDays, limit)
        repeat(n) { recorder.inputQueued() }
        return n
    }

    /** Processes one batch; returns how many inputs were claimed. */
    suspend fun runOnce(limit: Int): Int {
        val batch = sources.queue.claim(limit)
        for (item in batch) {
            val outcome = if (item.attempts >= MAX_ATTEMPTS) {
                // Reclaimed after an expired lease too often: it keeps losing its worker. Terminal.
                Outcome.Done(ShadowCompletion(CLAIM_EXHAUSTED))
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
        /** The item's metrics, run only once its row is written. */
        val emit: List<() -> Unit>

        data class Done(val completion: ShadowCompletion, override val emit: List<() -> Unit> = emptyList()) : Outcome
        data class Retry(val label: String, override val emit: List<() -> Unit> = emptyList()) : Outcome
    }

    /**
     * Renews the lease before an item is processed: true = still ours, false = another claim took the row
     * over, null = the renewal itself failed (logged; the item is retried).
     */
    private suspend fun renew(item: QueuedShadowInput): Boolean? = runCatching { sources.queue.touch(item) }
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
                is Outcome.Retry -> if (item.attempts + 1 >= MAX_ATTEMPTS) {
                    complete(item, Outcome.Done(ShadowCompletion("${outcome.label}$EXHAUSTED_SUFFIX")))
                } else {
                    sources.queue.retryLater(item, outcome.label)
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
        val written = sources.queue.complete(item, done.completion)
        if (written) {
            meters?.let {
                Counter.builder(COMPLETED).tag(TAG_CONSUMER, CONSUMER).tag("outcome", done.completion.outcome)
                    .register(it).increment()
            }
            if (done.completion.outcome.endsWith(EXHAUSTED_SUFFIX)) recorder.evidenceLost(done.completion.outcome)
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
        val legacy = sources.legacy.load(item.kind, item.sourceId)
            ?: return Outcome.Done(ShadowCompletion("SOURCE_MISSING"))
        // No pin: an operator-managed rate no revision governs, so there is no IR to compare with.
        val revisionId = legacy.productRevisionId
            ?: return notComparable(ShadowNotComparable.NO_IR, label = "NO_PIN")
        val revision = when (val resolved = resolver.resolve(revisionId, legacy.pinnedContentHash)) {
            is VerifiedRevisionResolver.Resolution.Refused ->
                return notComparable(resolved.reason, resolved.retry, resolved.label)
            is VerifiedRevisionResolver.Resolution.Loaded -> resolved.revision
        }
        val results = try {
            comparator.compare(revision, legacy)
        } catch (e: ProductEvaluationException) {
            log.warnf("product shadow: IR of %s not evaluable: %s", revision.productCode, e.message)
            return notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
        }
        return record(revision.productCode, results)
    }

    /** Counts every result; the queue row keeps the compared amounts (the first divergence, if any). */
    private fun record(productCode: String, results: List<InterestShadowResult>): Outcome.Done {
        val compared = results.filterIsInstance<InterestShadowResult.Compared>()
        val unmapped = results.count { it is InterestShadowResult.Unmapped }
        val emit = listOf {
            compared.forEach { recorder.compared(productCode, it.ruleId, it.diverged) }
            repeat(unmapped) { recorder.notComparable(ShadowNotComparable.RULE_UNMAPPED) }
        }
        val shown = compared.firstOrNull { it.diverged } ?: compared.firstOrNull()
        val outcome = when {
            compared.any { it.diverged } -> "DIVERGED"
            unmapped > 0 -> "RULE_UNMAPPED"
            // Nothing was compared: that must never read as agreement (ADR-0252 phase 0, #13765).
            compared.isEmpty() -> NOTHING_COMPARED
            else -> "AGREED"
        }
        return Outcome.Done(ShadowCompletion(outcome, shown?.ruleId, shown?.legacyAmount, shown?.irAmount), emit)
    }

    private fun notComparable(
        reason: ShadowNotComparable,
        retry: Boolean = false,
        label: String = reason.name,
    ): Outcome {
        val emit = listOf { recorder.notComparable(reason) }
        return if (retry) Outcome.Retry(label, emit) else Outcome.Done(ShadowCompletion(label), emit)
    }

    private fun count(name: String, lossCause: String) {
        meters?.let { Counter.builder(name).tag(TAG_CONSUMER, CONSUMER).register(it).increment() }
        recorder.evidenceLost(lossCause)
    }

    companion object {
        const val MAX_ATTEMPTS = 12
        const val NOTHING_COMPARED = "NOTHING_COMPARED"

        /** A failure that says nothing about the IR; stored on the row, retried up to the attempt cap. */
        const val TRANSIENT_FAILURE = "TRANSIENT_FAILURE"

        /** Every attempt was used up by claims whose worker never wrote the row. */
        const val CLAIM_EXHAUSTED = "CLAIM_EXHAUSTED"
        const val EXHAUSTED_SUFFIX = "_EXHAUSTED"

        /** Every outcome that is retried, so each can also end with [EXHAUSTED_SUFFIX]. */
        private val RETRIED_OUTCOMES = listOf(
            ShadowNotComparable.REVISION_UNAVAILABLE.name,
            ShadowNotComparable.VERIFIER_UNAVAILABLE.name,
            TRANSIENT_FAILURE,
        )

        /** One increment per terminal queue row, by outcome. */
        const val COMPLETED = "openbank_product_shadow_completed_total"

        /** A queue row that could not be written; the lease offers it again. */
        const val PERSIST_FAILED = "openbank_product_shadow_persist_failed_total"

        /** An item whose claim another worker took over: this one wrote nothing. */
        const val LOST_LEASE = "openbank_product_shadow_lost_lease_total"
        private const val TAG_CONSUMER = "consumer"
        private const val CONSUMER = "interest"
    }
}
