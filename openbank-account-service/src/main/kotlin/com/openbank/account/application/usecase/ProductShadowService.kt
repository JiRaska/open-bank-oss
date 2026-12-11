// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.CatalogRevisionMismatchException
import com.openbank.account.application.port.out.CatalogRevisionUnavailableException
import com.openbank.account.application.port.out.ProductShadowQueuePort
import com.openbank.account.application.port.out.QueuedShadowInput
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.ShadowCompletion
import com.openbank.account.application.port.out.ShadowLegacySourcePort
import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.domain.model.ProductRevisionPin
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.PinnedRevisionLoader
import com.openbank.libs.productrevision.PinnedRevisionUnavailableException
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.productrevision.RevisionLoadOutcome
import com.openbank.libs.productrevision.SignedRevisionCopy
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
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

/**
 * The account opening shadow (ADR-0352 §6, §9): enqueues committed, pinned account openings,
 * re-decides each with the `onOpen` hook of the revision the account was pinned to at opening, and
 * records agreement per `ruleId` through the shared [ProductShadowRecorder]. It decides nothing and
 * writes nothing an opening reads: `AccountService.openAccount` stays the only decision path until a
 * later, separate switch.
 *
 * Trust: the IR is used only after [PinnedRevisionLoader] has verified the publish-path signature over
 * its canonical hash. With verification switched off ([verifier] null) nothing is compared, and that is
 * counted as its own reason, never as agreement. The loader is blocking (an OpenBao verify is an HTTP
 * call), so it runs on [Dispatchers.IO], never on the Vert.x event loop.
 */
class ProductShadowService(
    private val sources: ProductShadowSources,
    verifier: IrSignatureVerifierPort?,
    private val comparator: OpeningShadowComparator,
    private val recorder: ProductShadowRecorder,
    meters: MeterRegistry? = null,
) {
    private val verifiedSource = ConcurrentHashMap<RevisionIdentity, SignedRevisionCopy>()
    private val loader = verifier?.let { PinnedRevisionLoader({ pin -> verifiedSource[pin] }, it, meters) }
    private val log = Logger.getLogger(ProductShadowService::class.java)

    /** Enqueues newly committed openings; each is counted as a queued input. */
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

    /** One item's failure is that item's outcome, never the batch's. Cancellation and JVM errors propagate. */
    private suspend fun processGuarded(item: QueuedShadowInput): Outcome = runCatching { process(item) }
        .getOrElse { e ->
            if (e is CancellationException || e is Error) throw e
            log.warnf("product shadow: input %s not evaluable (%s)", item.id, e.javaClass.simpleName)
            notComparable(ShadowNotComparable.IR_EVALUATION_FAILED)
        }

    private suspend fun process(item: QueuedShadowInput): Outcome {
        val legacy = sources.legacy.load(item.accountId)
            ?: return Outcome.Done(ShadowCompletion("SOURCE_MISSING"))
        // A pin without an IR hash is a v1 compatibility projection: there is no IR to compare with.
        if (legacy.pin.irRevisionHash == null) return notComparable(ShadowNotComparable.NO_IR)
        val revisionId = legacy.pin.revisionId.toString()
        val stored = try {
            localCopy(revisionId)
        } catch (e: CatalogRevisionMismatchException) {
            log.warnf("product shadow: %s; copy not stored", e.message)
            return notComparable(ShadowNotComparable.VERIFICATION_FAILED)
        } ?: return notComparable(ShadowNotComparable.REVISION_UNAVAILABLE, retry = true)
        if (!stored.hasIr) return notComparable(ShadowNotComparable.NO_IR)
        val loader = loader ?: return notComparable(ShadowNotComparable.VERIFICATION_DISABLED)
        // The copy must be the revision the ACCOUNT is pinned to, never only what the copy claims.
        val pin = pinFor(stored, legacy.pin)
            ?: return notComparable(ShadowNotComparable.VERIFICATION_FAILED, label = "PIN_MISMATCH")
        val revision = try {
            load(loader, pin)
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
        return Outcome.Done(record(revision.productCode, results))
    }

    /** The pure, blocking loader call, off the event loop. */
    private suspend fun load(loader: PinnedRevisionLoader, pin: RevisionIdentity): ProductRevisionIr =
        withContext(Dispatchers.IO) { loader.load(pin) }

    private suspend fun localCopy(revisionId: String): StoredRevisionIr? = sources.copies.find(revisionId) ?: try {
        sources.catalog.fetch(revisionId)
    } catch (e: CatalogRevisionUnavailableException) {
        log.warnf("product shadow: revision %s unavailable (%s); retried later", revisionId, e.message)
        null
    }

    private fun record(productCode: String, results: List<OpeningShadowResult>): ShadowCompletion {
        val compared = results.filterIsInstance<OpeningShadowResult.Compared>()
        compared.forEach { recorder.compared(productCode, it.ruleId, it.diverged) }
        results.filterIsInstance<OpeningShadowResult.Unmapped>()
            .forEach { _ -> recorder.notComparable(ShadowNotComparable.RULE_UNMAPPED) }
        val diverged = compared.firstOrNull { it.diverged }
        return when {
            diverged != null -> ShadowCompletion("DIVERGED", diverged.ruleId)
            results.any { it is OpeningShadowResult.Unmapped } -> ShadowCompletion("RULE_UNMAPPED")
            // Nothing was compared: that must never read as agreement (ADR-0252 phase 0).
            compared.isEmpty() -> ShadowCompletion(NOTHING_COMPARED)
            else -> ShadowCompletion("AGREED", compared.first().ruleId)
        }
    }

    private fun pinFor(stored: StoredRevisionIr, accountPin: ProductRevisionPin): RevisionIdentity? {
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
        verifiedSource.putIfAbsent(identity, SignedRevisionCopy(json, identity, signature))
        return identity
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
