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
    private val meters: io.micrometer.core.instrument.MeterRegistry? = null,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** Facts billing has no read port for; the same set `decision-mode: ir` refuses on. */
    private val unsuppliedFacts: Set<String> = BILLING_UNSUPPLIED_FACTS,
) {
    private val log = org.jboss.logging.Logger.getLogger(ProductShadowService::class.java)

    init {
        // The pre-switch signal must read 0, not absent, until a revision first trips it.
        recorder.registerEagerly(ShadowNotComparable.IR_FACT_UNSUPPORTED)
    }

    /** Processes one batch; returns how many inputs were claimed. */
    suspend fun runOnce(limit: Int): Int {
        val result = runBatch(limit)
        result.queueFailure?.let { throw it }
        return result.claimed
    }

    internal data class BatchResult(
        val claimed: Int,
        val compared: Int,
        val incomplete: Int,
        val queueFailure: Exception? = null,
    )

    @Suppress("TooGenericExceptionCaught") // Preserve completed outcomes before propagating a queue failure.
    internal suspend fun runBatch(limit: Int): BatchResult {
        val batch = queue.claim(limit)
        var compared = 0
        var incomplete = 0
        for (item in batch) {
            try {
                when (persistOutcome(item, processGuarded(item))) {
                    Comparison.Compared -> compared++
                    Comparison.Incomplete -> incomplete++
                    Comparison.NoComparableInput -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return BatchResult(batch.size, compared, incomplete, failure)
            }
        }
        return BatchResult(batch.size, compared, incomplete)
    }

    private suspend fun persistOutcome(item: QueuedShadowInput, outcome: Outcome): Comparison = when (outcome) {
        is Outcome.Done -> {
            queue.complete(item.id, outcome.label, outcome.compared)
            when {
                outcome.compared -> Comparison.Compared
                outcome.label == NO_FEES -> Comparison.NoComparableInput
                else -> Comparison.Incomplete
            }
        }
        is Outcome.Retry -> {
            if (item.attempts + 1 >= maxAttempts) {
                queue.complete(item.id, "${outcome.label}_EXHAUSTED", compared = false)
            } else {
                queue.retryLater(item.id, outcome.label)
            }
            Comparison.Incomplete
        }
    }

    private sealed interface Comparison {
        data object Compared : Comparison
        data object Incomplete : Comparison
        data object NoComparableInput : Comparison
    }

    private sealed interface Outcome {
        val label: String

        /** [compared] is true when the IR re-decided the input, so its frozen facts are no longer needed. */
        data class Done(override val label: String, val compared: Boolean = false) : Outcome
        data class Retry(override val label: String) : Outcome
    }

    /**
     * One item's failure is that item's outcome, never the batch's: an unexpected exception (an NPE or a
     * DateTimeException from the interpreter, an unmappable row) completes the item as
     * IR_EVALUATION_FAILED instead of escaping, which would leave it to be re-claimed ahead of every other
     * row on each run. Cancellation and JVM errors still propagate.
     */
    private suspend fun processGuarded(item: QueuedShadowInput): Outcome = runCatching { process(item) }
        .getOrElse { e ->
            if (e is CancellationException || e is Error) throw e
            log.warnf("product shadow: input %s not evaluable (%s)", item.id, e.javaClass.simpleName)
            notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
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
        return Outcome.Done(record(revision.productCode, results), compared = fullyCompared)
    }

    /** Counts every result and returns the input's overall outcome. */
    private fun record(productCode: String, results: List<FeeShadowResult>): String {
        var diverged = false
        var unmapped = false
        var unknownInput = false
        for (r in results) {
            when (r) {
                is FeeShadowResult.Compared -> {
                    recorder.compared(productCode, r.ruleId, r.diverged)
                    diverged = diverged || r.diverged
                }
                is FeeShadowResult.UnknownInput -> {
                    recorder.notComparable(ShadowNotComparable.INPUT_UNKNOWN)
                    unknownInput = true
                }
                is FeeShadowResult.Unmapped -> {
                    recorder.notComparable(ShadowNotComparable.RULE_UNMAPPED)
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
                meters?.let {
                    Counter.builder(NOTHING_TO_COMPARE)
                        .description("Shadow inputs with no fee on either side, so nothing compared (ADR-0352)")
                        .register(it).increment()
                }
                NO_FEES
            }
            else -> "AGREED"
        }
    }

    private fun notComparable(reason: ShadowNotComparable, retry: Boolean = false): Outcome {
        recorder.notComparable(reason)
        return if (retry) Outcome.Retry(reason.name) else Outcome.Done(reason.name)
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 12
        const val NO_FEES = "NO_FEES"
        const val NOTHING_TO_COMPARE = "openbank_billing_product_shadow_nothing_to_compare_total"
    }
}
