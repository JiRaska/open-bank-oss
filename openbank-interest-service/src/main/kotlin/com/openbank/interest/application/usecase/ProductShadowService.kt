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
) {
    private val log = Logger.getLogger(ProductShadowService::class.java)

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
            when (val outcome = processGuarded(item)) {
                is Outcome.Done -> sources.queue.complete(item.id, outcome.completion)
                is Outcome.Retry -> if (item.attempts + 1 >= MAX_ATTEMPTS) {
                    sources.queue.complete(item.id, ShadowCompletion("${outcome.label}_EXHAUSTED"))
                } else {
                    sources.queue.retryLater(item.id, outcome.label)
                }
            }
        }
        return batch.size
    }

    private sealed interface Outcome {
        data class Done(val completion: ShadowCompletion) : Outcome
        data class Retry(val label: String) : Outcome
    }

    /**
     * One item's failure is that item's outcome, never the batch's (the #13765 hardening): an unexpected
     * exception completes the item as IR_EVALUATION_FAILED instead of escaping and being re-claimed ahead
     * of every other row on each run. Cancellation and JVM errors still propagate.
     */
    private suspend fun processGuarded(item: QueuedShadowInput): Outcome = runCatching { process(item) }
        .getOrElse { e ->
            if (e is CancellationException || e is Error) throw e
            log.warnf("product shadow: input %s not evaluable (%s)", item.id, e.javaClass.simpleName)
            notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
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
        return Outcome.Done(record(revision.productCode, results))
    }

    /** Counts every result; the queue row keeps the compared amounts (the first divergence, if any). */
    private fun record(productCode: String, results: List<InterestShadowResult>): ShadowCompletion {
        val compared = results.filterIsInstance<InterestShadowResult.Compared>()
        compared.forEach { recorder.compared(productCode, it.ruleId, it.diverged) }
        results.filterIsInstance<InterestShadowResult.Unmapped>()
            .forEach { _ -> recorder.notComparable(ShadowNotComparable.RULE_UNMAPPED) }
        val shown = compared.firstOrNull { it.diverged } ?: compared.firstOrNull()
        val outcome = when {
            compared.any { it.diverged } -> "DIVERGED"
            results.any { it is InterestShadowResult.Unmapped } -> "RULE_UNMAPPED"
            // Nothing was compared: that must never read as agreement (ADR-0252 phase 0, #13765).
            compared.isEmpty() -> NOTHING_COMPARED
            else -> "AGREED"
        }
        return ShadowCompletion(outcome, shown?.ruleId, shown?.legacyAmount, shown?.irAmount)
    }

    private fun notComparable(
        reason: ShadowNotComparable,
        retry: Boolean = false,
        label: String = reason.name,
    ): Outcome {
        recorder.notComparable(reason)
        return if (retry) Outcome.Retry(label) else Outcome.Done(ShadowCompletion(label))
    }

    companion object {
        const val MAX_ATTEMPTS = 12
        const val NOTHING_COMPARED = "NOTHING_COMPARED"
    }
}
