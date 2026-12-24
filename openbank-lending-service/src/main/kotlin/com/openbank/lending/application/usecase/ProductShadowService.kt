// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.QueuedRepaymentShadow
import com.openbank.lending.application.port.out.RepaymentShadowCompletion
import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import org.jboss.logging.Logger
import kotlin.coroutines.cancellation.CancellationException

/**
 * Lending's shadow comparator (ADR-0352 phase 3): decides each captured repayment again with the
 * signature-verified product IR of the revision the loan is pinned to, and records agreement or divergence.
 * It decides nothing and posts nothing; lending's own split stays the only one.
 */
class ProductShadowService(
    private val queue: RepaymentShadowQueuePort,
    private val resolver: VerifiedRevisionResolver,
    private val comparator: RepaymentShadowComparator,
    private val recorder: ProductShadowRecorder,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    private val log = Logger.getLogger(ProductShadowService::class.java)

    /** Processes one batch; returns how many inputs were claimed. */
    suspend fun runOnce(limit: Int): Int {
        val batch = queue.claim(limit)
        for (item in batch) {
            when (val outcome = processGuarded(item)) {
                is Outcome.Done -> queue.complete(item.id, outcome.completion)
                is Outcome.Retry -> if (item.attempts + 1 >= maxAttempts) {
                    queue.complete(item.id, RepaymentShadowCompletion("${outcome.label}_EXHAUSTED", false))
                } else {
                    queue.retryLater(item.id, outcome.label)
                }
            }
        }
        return batch.size
    }

    private sealed interface Outcome {
        data class Done(val completion: RepaymentShadowCompletion) : Outcome
        data class Retry(val label: String) : Outcome
    }

    /** One input's failure is that input's outcome, never the batch's. Cancellation still propagates. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun processGuarded(item: QueuedRepaymentShadow): Outcome = try {
        process(item)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // The class only: an evaluation message can carry amounts.
        log.warnf("product shadow: input %s not evaluable (%s)", item.id, e.javaClass.simpleName)
        notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
    }

    private suspend fun process(item: QueuedRepaymentShadow): Outcome {
        val input = item.input ?: return notComparable(ShadowNotComparable.INPUT_UNKNOWN)
        val pin = input.pin ?: return notComparable(ShadowNotComparable.PIN_UNKNOWN, eraseAmounts = true)
        val identity = pin.identity ?: return notComparable(ShadowNotComparable.NO_IR, eraseAmounts = true)
        // It pays one named installment in full, due or not, and never walks the allocation order: the IR's
        // rule answers a different question, so an equal split would be a coincidence and not agreement.
        if (input.source == RepaymentSource.INSTALLMENT) {
            return notComparable(ShadowNotComparable.OUT_OF_SCOPE, eraseAmounts = true)
        }
        val revision = when (val resolved = resolver.resolve(identity)) {
            is VerifiedRevisionResolver.Resolution.Refused -> return notComparable(resolved.reason, resolved.retry)
            is VerifiedRevisionResolver.Resolution.Loaded -> resolved.revision
        }
        val unsupplied = revision.unsuppliedRepaymentFacts()
        if (unsupplied.isNotEmpty()) {
            log.warnf("product shadow: %s reads facts lending never supplies %s", revision.productCode, unsupplied)
            return notComparable(ShadowNotComparable.IR_FACT_UNSUPPORTED)
        }
        val result = comparator.compare(revision, input) ?: return notComparable(ShadowNotComparable.RULE_UNMAPPED)
        return compared(revision.productCode, input, result)
    }

    private fun compared(product: String, input: RepaymentShadowInput, result: RepaymentShadowResult): Outcome {
        val diverged = result.diverged.isNotEmpty()
        recorder.compared(product, result.ruleId, diverged)
        if (diverged) {
            log.warnf(
                "product shadow: %s rule %s decided input %s differently: %s",
                product,
                result.ruleId,
                input.id,
                result.diverged,
            )
        }
        // A divergence keeps its amounts until retention, so it can be explained.
        return Outcome.Done(
            RepaymentShadowCompletion(if (diverged) DIVERGED else AGREED, !diverged, result.ruleId, result.diverged),
        )
    }

    /** Amounts are erased at once only where no later fix could make the input comparable. */
    private fun notComparable(
        reason: ShadowNotComparable,
        retry: Boolean = false,
        eraseAmounts: Boolean = false,
    ): Outcome {
        recorder.notComparable(reason)
        return if (retry) {
            Outcome.Retry(reason.name)
        } else {
            Outcome.Done(RepaymentShadowCompletion(reason.name, eraseAmounts))
        }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 12
        const val AGREED = "AGREED"
        const val DIVERGED = "DIVERGED"
    }
}
