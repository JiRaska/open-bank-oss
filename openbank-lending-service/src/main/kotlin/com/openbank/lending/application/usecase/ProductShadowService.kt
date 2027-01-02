// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.QueuedRepaymentShadow
import com.openbank.lending.application.port.out.RepaymentShadowCompletion
import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.domain.model.ProductIrState
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.jboss.logging.Logger
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException

/**
 * Lending's shadow comparator (ADR-0352 phase 3): decides each captured repayment again with the
 * signature-verified product IR of the revision the loan is pinned to, and records agreement or divergence.
 * It decides nothing and posts nothing; lending's own split stays the only one.
 *
 * Every metric of an input is emitted only after its row was written, and `compared` or `not_comparable` only
 * once, at its final outcome. A retry is counted apart.
 */
class ProductShadowService(
    private val queue: RepaymentShadowQueuePort,
    private val resolver: VerifiedRevisionResolver,
    private val comparator: RepaymentShadowComparator,
    private val recorder: ProductShadowRecorder,
    private val meters: MeterRegistry,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    private val log = Logger.getLogger(ProductShadowService::class.java)

    init {
        // Every series an alert reads must be 0, not absent, until its first event.
        ShadowNotComparable.entries.forEach { recorder.registerEagerly(it) }
        recorder.registerRetried(RETRIED_OUTCOMES)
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

    /** Processes one batch; returns how many inputs were claimed. One input's failure never stops the batch. */
    suspend fun runOnce(limit: Int): Int {
        val batch = queue.claim(limit)
        for (item in batch) {
            val outcome = if (item.attempts >= maxAttempts) {
                // Its lease ran out too often: whatever it is, it keeps stopping the run that claims it.
                Outcome.Done(RepaymentShadowCompletion(CLAIM_EXHAUSTED, false)) {
                    recorder.notComparable(ShadowNotComparable.PROCESSING_FAILED)
                    recorder.evidenceLost(CLAIM_EXHAUSTED)
                }
            } else {
                when (renew(item)) {
                    // Another run holds the row now: it decides and counts, this one does neither.
                    false -> continue
                    true -> processGuarded(item)
                    null -> transientFailure()
                }
            }
            settle(item, outcome)
        }
        return batch.size
    }

    private sealed interface Outcome {
        /** [emit] counts the outcome, once the row carries it. */
        class Done(val completion: RepaymentShadowCompletion, val emit: () -> Unit) : Outcome

        /** [reason] is what the input counts as if this was its last attempt. */
        class Retry(val label: String, val reason: ShadowNotComparable) : Outcome
    }

    /** True = the claim is still ours, false = it was taken over, null = the renewal itself failed. */
    private suspend fun renew(item: QueuedRepaymentShadow): Boolean? = runCatching { queue.touch(item) }.fold(
        onSuccess = { held ->
            if (!held) count(LOST_LEASE, ProductShadowRecorder.CAUSE_LOST_LEASE)
            held
        },
        onFailure = { e ->
            e.rethrowIfFatal()
            log.warnf("product shadow: lease renewal of %s failed (%s)", item.id, e.javaClass.simpleName)
            count(TOUCH_FAILED, lossCause = null)
            null
        },
    )

    /**
     * Writes the row and only then counts. A write the claim no longer permits counts nothing but the lost
     * lease. A write that fails leaves the row claimed: the lease offers it again, one attempt older.
     */
    private suspend fun settle(item: QueuedRepaymentShadow, outcome: Outcome) {
        runCatching {
            when (outcome) {
                is Outcome.Done -> queue.complete(item, outcome.completion) to outcome.emit
                is Outcome.Retry -> if (item.attempts + 1 >= maxAttempts) {
                    val exhausted = "${outcome.label}$EXHAUSTED_SUFFIX"
                    queue.complete(item, RepaymentShadowCompletion(exhausted, false)) to {
                        recorder.notComparable(outcome.reason)
                        recorder.evidenceLost(exhausted)
                    }
                } else {
                    queue.retryLater(item, outcome.label) to { recorder.retried(outcome.label) }
                }
            }
        }.onSuccess { (written, emit) ->
            if (written) emit() else count(LOST_LEASE, ProductShadowRecorder.CAUSE_LOST_LEASE)
        }.onFailure { e ->
            e.rethrowIfFatal()
            log.warnf("product shadow: input %s, outcome not written (%s)", item.id, e.javaClass.simpleName)
            count(PERSIST_FAILED, ProductShadowRecorder.CAUSE_PERSIST_FAILED)
        }
    }

    /**
     * Only an evaluation defect is a verdict on the IR. Anything else thrown here (a database failover, a pool
     * timeout, a client's checked exception) says nothing about it, so the input is tried again.
     */
    private suspend fun processGuarded(item: QueuedRepaymentShadow): Outcome = runCatching { process(item) }
        .getOrElse { e ->
            e.rethrowIfFatal()
            // The class only: a message can carry amounts.
            log.warnf("product shadow: input %s not processed (%s)", item.id, e.javaClass.simpleName)
            if (e is ProductEvaluationException) {
                notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
            } else {
                transientFailure()
            }
        }

    private fun transientFailure() = Outcome.Retry(TRANSIENT_FAILURE, ShadowNotComparable.PROCESSING_FAILED)

    private fun count(name: String, lossCause: String?) {
        Counter.builder(name).tag("consumer", SHADOW_CONSUMER).register(meters).increment()
        lossCause?.let { recorder.evidenceLost(it) }
    }

    private suspend fun process(item: QueuedRepaymentShadow): Outcome {
        val input = item.input ?: return notComparable(ShadowNotComparable.INPUT_UNKNOWN)
        val pin = input.pin ?: return notComparable(ShadowNotComparable.PIN_UNKNOWN, eraseAmounts = true)
        val identity = pin.identity ?: return notComparable(
            if (pin.state == ProductIrState.NONE) ShadowNotComparable.NO_IR else ShadowNotComparable.PIN_INCOMPLETE,
            eraseAmounts = true,
        )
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
        ) { recorder.compared(product, result.ruleId, diverged) }
    }

    /** Amounts are erased at once only where no later fix could make the input comparable. */
    private fun notComparable(
        reason: ShadowNotComparable,
        retry: Boolean = false,
        eraseAmounts: Boolean = false,
    ): Outcome = if (retry) {
        Outcome.Retry(reason.name, reason)
    } else {
        Outcome.Done(RepaymentShadowCompletion(reason.name, eraseAmounts)) { recorder.notComparable(reason) }
    }

    companion object {
        /** With the queue's back-off (10 minutes doubling to 12 hours) the last attempt is about 5 days in. */
        const val DEFAULT_MAX_ATTEMPTS = 16
        const val AGREED = "AGREED"
        const val DIVERGED = "DIVERGED"
        const val TRANSIENT_FAILURE = "TRANSIENT_FAILURE"
        const val CLAIM_EXHAUSTED = "CLAIM_EXHAUSTED"
        const val EXHAUSTED_SUFFIX = "_EXHAUSTED"

        /** The input's facts reached their retention age before it was compared. */
        const val FACTS_EXPIRED = "FACTS_EXPIRED"

        /** Every outcome that is retried, so each can also end with [EXHAUSTED_SUFFIX]. */
        private val RETRIED_OUTCOMES = listOf(
            ShadowNotComparable.REVISION_UNAVAILABLE.name,
            ShadowNotComparable.VERIFIER_UNAVAILABLE.name,
            TRANSIENT_FAILURE,
        )

        // The same series account-service records.
        /** A row whose outcome could not be written; its lease offers it again. */
        const val PERSIST_FAILED = "openbank_product_shadow_persist_failed_total"

        /** A claim another run took over: nothing was written or counted under it. */
        const val LOST_LEASE = "openbank_product_shadow_lost_lease_total"

        /** A lease renewal that failed outright; the input is retried. */
        const val TOUCH_FAILED = "openbank_product_shadow_touch_failed_total"
    }
}

private fun Throwable.rethrowIfFatal() {
    if (this is CancellationException || this is Error) throw this
}
