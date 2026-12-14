// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionMismatchException
import com.openbank.account.application.port.out.CatalogRevisionNotFoundException
import com.openbank.account.application.port.out.CatalogRevisionUnavailableException
import com.openbank.account.application.port.out.ProductShadowQueuePort
import com.openbank.account.application.port.out.QueuedShadowInput
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.ShadowCompletion
import com.openbank.account.application.port.out.ShadowLegacySourcePort
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.domain.model.ProductRevisionPin
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.RevisionLoadOutcome
import com.openbank.libs.productrevision.SignedRevisionCopy
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jboss.logging.Logger
import java.util.concurrent.ConcurrentHashMap

/** The collaborators [ProductShadowService] reads from; grouped so the constructor stays under detekt's limit. */
data class ProductShadowSources(
    val queue: ProductShadowQueuePort,
    val legacy: ShadowLegacySourcePort,
    val copies: RevisionIrCopyPort,
    val catalog: CatalogRevisionIrPort,
)

/** Observable comparison work after the queue accepts this claim's outcome. */
data class ProductShadowWork(val comparisons: Int = 0, val failureReason: String? = null)

/**
 * The account opening shadow (ADR-0352 §6, §9): enqueues committed, pinned account openings,
 * re-decides each with the `onOpen` hook of the revision the account was pinned to at opening, and
 * records agreement per `ruleId` through the shared [ProductShadowRecorder]. It decides nothing and
 * writes nothing an opening reads: `AccountService.openAccount` stays the only decision path until a
 * later, separate switch.
 *
 * Trust: the IR is used only after [PinnedRevisionLoader] has verified the publish-path signature over
 * its canonical hash. With verification switched off ([verifier] null) nothing is fetched and nothing is
 * compared, and that is counted as its own reason, never as agreement. The loader is blocking (an OpenBao
 * verify is an HTTP call), so it runs on [Dispatchers.IO], never on the Vert.x event loop.
 *
 * Accounting: every metric an item produces is emitted only after its queue row was written, so a
 * retried item never double-counts a comparison; every terminal row is also counted once on
 * [COMPLETED]`{outcome}`, so inputs reconcile with outcomes. A transient failure (database, network)
 * is retried and eventually exhausted, never recorded as an IR verdict.
 */
class ProductShadowService(
    private val sources: ProductShadowSources,
    verifier: IrSignatureVerifierPort?,
    private val comparator: OpeningShadowComparator,
    private val recorder: ProductShadowRecorder,
    private val meters: MeterRegistry? = null,
) {
    /** Only the copy being verified right now, for the loader's source; removed again after every load. */
    private val inFlight = ConcurrentHashMap<RevisionIdentity, SignedRevisionCopy>()
    private val loader = verifier?.let { PinnedRevisionLoader({ pin -> inFlight[pin] }, it, meters) }
    private val log = Logger.getLogger(ProductShadowService::class.java)

    /** Enqueues newly committed openings; each is counted as a queued input. */
    suspend fun intake(lookbackDays: Long, limit: Int): Int {
        val n = sources.queue.intake(lookbackDays, limit)
        repeat(n) { recorder.inputQueued() }
        return n
    }

    /** Deletes completed queue rows older than [retentionDays]. */
    suspend fun purge(retentionDays: Long): Int = sources.queue.purgeDone(retentionDays)

    /** Processes one batch and returns how many inputs were claimed, independent of comparison progress. */
    suspend fun runOnce(limit: Int, onSettled: (ProductShadowWork) -> Unit = {}): Int {
        val batch = sources.queue.claim(limit)
        for (item in batch) {
            val outcome = if (item.attempts >= MAX_ATTEMPTS) {
                // Reclaimed after its lease expired too often: it keeps killing its claimer. Terminal.
                Outcome.Done(ShadowCompletion(CLAIM_EXHAUSTED), work = ProductShadowWork(failureReason = "exhausted"))
            } else {
                when (renew(item)) {
                    // Another claimer holds the row now: process nothing, write nothing, emit nothing.
                    false -> continue
                    true -> processGuarded(item)
                    null -> Outcome.Retry(TRANSIENT_FAILURE)
                }
            }
            settle(item, outcome)?.let(onSettled)
        }
        return batch.size
    }

    /**
     * Renews the lease before an item is processed, fenced by the claim token: true = still ours, false =
     * the lease was taken over (counted [LOST_LEASE]), null = the renewal itself failed (logged, counted).
     */
    private suspend fun renew(item: QueuedShadowInput): Boolean? = runCatching { sources.queue.touch(item) }
        .fold(
            onSuccess = { held ->
                if (!held) meters.countShadow(LOST_LEASE)
                held
            },
            onFailure = { e ->
                if (e is CancellationException || e is Error) throw e
                log.warnf("product shadow: lease renewal of %s failed (%s)", item.id, e.javaClass.simpleName)
                meters.countShadow(TOUCH_FAILED)
                null
            },
        )

    private sealed interface Outcome {
        val emit: List<() -> Unit>

        data class Done(
            val completion: ShadowCompletion,
            override val emit: List<() -> Unit> = emptyList(),
            val work: ProductShadowWork? = null,
        ) : Outcome
        data class Retry(val label: String, override val emit: List<() -> Unit> = emptyList()) : Outcome
    }

    /**
     * Writes the row, then (only then) emits the item's metrics. A write the claim token no longer permits
     * emits nothing and is counted [LOST_LEASE]; a failed write is logged and counted, not thrown.
     */
    private suspend fun settle(item: QueuedShadowInput, outcome: Outcome): ProductShadowWork? = runCatching {
        when (outcome) {
            is Outcome.Done -> complete(item, outcome.completion)
            is Outcome.Retry -> if (item.attempts + 1 >= MAX_ATTEMPTS) {
                complete(item, ShadowCompletion("${outcome.label}$EXHAUSTED_SUFFIX"))
            } else {
                sources.queue.retryLater(item, outcome.label)
            }
        }
    }.fold(
        onSuccess = { written ->
            if (written) {
                outcome.emit.forEach { it() }
                when (outcome) {
                    is Outcome.Done -> outcome.work
                    is Outcome.Retry -> ProductShadowWork(failureReason = "retry")
                }
            } else {
                meters.countShadow(LOST_LEASE)
                null
            }
        },
        onFailure = { e ->
            if (e is CancellationException || e is Error) throw e
            // The row stays CLAIMED; the lease reclaims it with attempts + 1, so it cannot return forever.
            log.warnf("product shadow: queue row %s not written (%s)", item.id, e.javaClass.simpleName)
            meters.countShadow(PERSIST_FAILED)
            ProductShadowWork(failureReason = "persist")
        },
    )

    private suspend fun complete(item: QueuedShadowInput, completion: ShadowCompletion): Boolean {
        val written = sources.queue.complete(item, completion)
        if (written) {
            meters?.let {
                Counter.builder(COMPLETED).tag(TAG_CONSUMER, CONSUMER).tag("outcome", completion.outcome)
                    .register(it).increment()
            }
        }
        return written
    }

    /**
     * Only an evaluation defect is a verdict on the IR; anything else (a database failover, a pool
     * timeout) is transient and retried. Cancellation and JVM errors propagate.
     */
    private suspend fun processGuarded(item: QueuedShadowInput): Outcome = runCatching { process(item) }
        .getOrElse { e ->
            if (e is CancellationException || e is Error) throw e
            if (e is ProductEvaluationException) {
                notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
            } else {
                log.warnf("product shadow: input %s failed transiently (%s); retried", item.id, e.javaClass.simpleName)
                Outcome.Retry(TRANSIENT_FAILURE)
            }
        }

    private suspend fun process(item: QueuedShadowInput): Outcome {
        val legacy = sources.legacy.load(item.accountId)
            ?: return notComparable(ShadowNotComparable.INPUT_UNKNOWN, label = SOURCE_MISSING)
        // A pin without an IR hash is a v1 compatibility projection: there is no IR to compare with.
        if (legacy.pin.irRevisionHash == null) return notComparable(ShadowNotComparable.NO_IR)
        // Verification off: nothing may be compared, so nothing is fetched either.
        val loader = loader ?: return notComparable(ShadowNotComparable.VERIFICATION_DISABLED)
        val revisionId = legacy.pin.revisionId.toString()
        val stored = try {
            localCopy(revisionId)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product shadow: %s; copy not stored", e.message)
            return notComparable(ShadowNotComparable.VERIFICATION_FAILED)
        } catch (e: CatalogRevisionNotFoundException) {
            log.warnf("product shadow: %s", e.message)
            return notComparable(ShadowNotComparable.REVISION_UNAVAILABLE, label = REVISION_NOT_FOUND)
        } ?: return notComparable(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        // The account's pin names an IR hash; a copy without IR contradicts it and is never stored.
        if (!stored.hasIr) return notComparable(ShadowNotComparable.VERIFICATION_FAILED, label = PIN_MISMATCH)
        // The copy must be the revision the ACCOUNT is pinned to, never only what the copy claims.
        val (pin, copy) = pinFor(stored, legacy.pin)
            ?: return notComparable(ShadowNotComparable.VERIFICATION_FAILED, label = PIN_MISMATCH)
        val revision = try {
            loadVerified(loader, inFlight, pin, copy)
        } catch (e: PinnedRevisionUnavailableException) {
            return if (e.outcome == RevisionLoadOutcome.VERIFIER_UNAVAILABLE) {
                notComparable(ShadowNotComparable.VERIFIER_UNAVAILABLE, retry = true)
            } else {
                notComparable(ShadowNotComparable.VERIFICATION_FAILED)
            }
        }
        val results = try {
            comparator.compare(revision, legacy)
        } catch (e: ProductEvaluationException) {
            log.warnf("product shadow: onOpen of %s not evaluable: %s", revision.productCode, e.message)
            return notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
        }
        // Verified: only now may the immutable local copy be written (or must it equal what is there).
        if (sources.copies.store(stored) != stored) return notComparable(ShadowNotComparable.VERIFICATION_FAILED)
        val (completion, emit, work) = record(recorder, revision.productCode, results)
        return Outcome.Done(completion, emit, work)
    }

    private suspend fun localCopy(revisionId: String): StoredRevisionIr? = sources.copies.find(revisionId) ?: try {
        sources.catalog.fetch(revisionId)
    } catch (e: CatalogRevisionUnavailableException) {
        log.warnf("product shadow: revision %s unavailable (%s); retried later", revisionId, e.message)
        null
    }

    private fun notComparable(
        reason: ShadowNotComparable,
        retry: Boolean = false,
        label: String = reason.name,
    ): Outcome {
        val emit = listOf { recorder.notComparable(reason) }
        if (retry) return Outcome.Retry(label, emit)
        val work = when (reason) {
            ShadowNotComparable.NO_IR,
            ShadowNotComparable.VERIFICATION_DISABLED,
            ShadowNotComparable.INPUT_UNKNOWN,
            -> null
            else -> ProductShadowWork(failureReason = "comparison_unavailable")
        }
        return Outcome.Done(ShadowCompletion(label), emit, work)
    }

    companion object {
        const val MAX_ATTEMPTS = 12
        const val NOTHING_COMPARED = "NOTHING_COMPARED"
        const val SOURCE_MISSING = "SOURCE_MISSING"
        const val PIN_MISMATCH = "PIN_MISMATCH"
        const val REVISION_NOT_FOUND = "REVISION_NOT_FOUND"
        const val TRANSIENT_FAILURE = "TRANSIENT_FAILURE"
        const val CLAIM_EXHAUSTED = "CLAIM_EXHAUSTED"
        const val EXHAUSTED_SUFFIX = "_EXHAUSTED"

        /** One series per terminal queue row, by outcome: what reconciles inputs with outcomes. */
        const val COMPLETED = "openbank_product_shadow_completed_total"

        /** A queue row that could not be written; the lease reclaims it. */
        const val PERSIST_FAILED = "openbank_product_shadow_persist_failed_total"

        /** An item whose claim another claimer took over: nothing processed or written by this claim. */
        const val LOST_LEASE = "openbank_product_shadow_lost_lease_total"

        /** A lease renewal that failed outright (the item is retried). */
        const val TOUCH_FAILED = "openbank_product_shadow_touch_failed_total"
        const val CONSUMER = "account"
        private const val TAG_CONSUMER = "consumer"
    }
}

/** The verified-to-be copy, only when it is exactly the revision the ACCOUNT is pinned to. */
internal fun pinFor(
    stored: StoredRevisionIr,
    accountPin: ProductRevisionPin,
): Pair<RevisionIdentity, SignedRevisionCopy>? {
    val identity = stored.identity ?: return null
    val matches = identity.revisionId == accountPin.revisionId &&
        stored.revisionId == accountPin.revisionId.toString() &&
        identity.revisionNumber == accountPin.revisionNumber &&
        identity.irVersion == accountPin.irVersion &&
        identity.revisionHash == accountPin.irRevisionHash &&
        stored.revisionHash == identity.revisionHash &&
        (accountPin.contentHash == null || stored.contentHash == accountPin.contentHash)
    if (!matches) return null
    val json = stored.irJson ?: return null
    val signature = stored.signature ?: return null
    return identity to SignedRevisionCopy(json, identity, signature)
}

/**
 * The pure, blocking loader call, off the event loop. The unverified copy is visible to the loader only for
 * this call ([inFlight] is the loader's source): a body that fails verification is never left behind.
 */
internal suspend fun loadVerified(
    loader: PinnedRevisionLoader,
    inFlight: ConcurrentHashMap<RevisionIdentity, SignedRevisionCopy>,
    pin: RevisionIdentity,
    copy: SignedRevisionCopy,
) = withContext(Dispatchers.IO) {
    inFlight[pin] = copy
    try {
        loader.load(pin)
    } finally {
        inFlight.remove(pin, copy)
    }
}

private data class RecordedComparison(
    val completion: ShadowCompletion,
    val emit: List<() -> Unit>,
    val work: ProductShadowWork?,
)

/** The item's terminal completion and the per-rule metrics to emit once it is written. */
private fun ProductShadowService.Companion.record(
    recorder: ProductShadowRecorder,
    productCode: String,
    results: List<OpeningShadowResult>,
): RecordedComparison {
    val compared = results.filterIsInstance<OpeningShadowResult.Compared>()
    val unmapped = results.count { it is OpeningShadowResult.Unmapped }
    val emit = compared.map { c -> { recorder.compared(productCode, c.ruleId, c.diverged) } } +
        List(unmapped) { { recorder.notComparable(ShadowNotComparable.RULE_UNMAPPED) } }
    val diverged = compared.firstOrNull { it.diverged }
    val completion = when {
        diverged != null -> ShadowCompletion("DIVERGED", diverged.ruleId)
        unmapped > 0 -> ShadowCompletion("RULE_UNMAPPED")
        // Nothing was compared: that must never read as agreement (ADR-0252 phase 0).
        compared.isEmpty() -> ShadowCompletion(NOTHING_COMPARED)
        else -> ShadowCompletion("AGREED", compared.first().ruleId)
    }
    val work = if (compared.isEmpty() && unmapped == 0) {
        null
    } else {
        ProductShadowWork(compared.size, failureReason = if (unmapped > 0) "rule_unmapped" else null)
    }
    return RecordedComparison(completion, emit, work)
}

private fun MeterRegistry?.countShadow(name: String) {
    this?.let { Counter.builder(name).tag("consumer", ProductShadowService.CONSUMER).register(it).increment() }
}
