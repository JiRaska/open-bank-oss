// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.application.port.out

import com.openbank.billing.domain.ProductShadowInput
import com.openbank.libs.productrevision.IrSignature
import java.util.UUID

/**
 * A queued legacy decision, claimed by one comparator run. [attempts] counts earlier retries and expired
 * claims; it differs between any two claims of one row, so it also identifies this claim. [input] is null
 * when the stored row could not be mapped back to a [ProductShadowInput]: the row is still handed to the
 * comparator, so it is completed instead of being re-claimed (and starving the queue) forever.
 */
data class QueuedShadowInput(val id: UUID, val input: ProductShadowInput?, val attempts: Int)

/**
 * The local outbox of legacy decisions awaiting comparison (ADR-0352 §6). Rows are written in the
 * assessment's own transaction ([BillingAssessmentRepository.persistWithPostingIntent]) and read
 * here, off the posting path.
 */
interface ProductShadowQueuePort {
    /**
     * Claims up to [limit] inputs that are due; a claim not completed within the lease is re-offered. An expired
     * claim counts as an attempt.
     */
    suspend fun claim(limit: Int): List<QueuedShadowInput>

    /**
     * Renews the lease of [item]'s claim. Like every write below it changes the row only while that claim
     * still holds it, and returns whether it did.
     */
    suspend fun touch(item: QueuedShadowInput): Boolean

    /**
     * Terminal: the input was compared or definitively could not be. [outcome] is recorded for audit.
     * [compared] is true only when the IR actually re-decided the input; only then are the frozen account
     * facts erased. A not-comparable input keeps them, so it can still be compared once the cause is fixed.
     */
    suspend fun complete(item: QueuedShadowInput, outcome: String, compared: Boolean): Boolean

    /** Transient failure: offered again after a back-off. */
    suspend fun retryLater(item: QueuedShadowInput, outcome: String): Boolean

    /**
     * Retention bound on the frozen account facts: erases them on up to [limit] rows captured more than
     * [maxAge] ago that still hold any, whatever their outcome. A row not yet DONE is closed as
     * `FACTS_EXPIRED`; a DONE row keeps its outcome. A row under a live claim is left for the next run.
     */
    suspend fun eraseExpiredFacts(maxAge: java.time.Duration, limit: Int): ErasedFacts
}

/** What one erasure did: [rows] lost their facts, and [unfinished] of those were closed without a verdict. */
data class ErasedFacts(val rows: Int, val unfinished: Int)

/**
 * A pinned revision's product IR as billing keeps it locally (ADR-0352 §6: the consumer's own
 * immutable copy, keyed by the catalog revision billing pins). [irJson] and [signature] are null
 * exactly when [hasIr] is false; an IR-bearing revision with no signature is recorded as
 * `hasIr = true, signature = null` and never trusted.
 */
data class StoredRevisionIr(
    val revisionId: String,
    val hasIr: Boolean,
    val revisionHash: String?,
    val irJson: String?,
    val signature: IrSignature?,
    val identity: com.openbank.billing.domain.ShadowRevisionIdentity? = null,
)

/** Billing's immutable local copies of pinned revisions' IR; written once per revision id. */
interface RevisionIrCopyPort {
    suspend fun find(revisionId: String): StoredRevisionIr?

    /** Insert-if-absent; returns the stored row (an earlier writer's, if one raced). */
    suspend fun store(copy: StoredRevisionIr): StoredRevisionIr
}

/**
 * The catalog answered with a revision other than the one asked for. Never stored, never retried: the
 * copy would be filed under an id it does not belong to.
 */
class CatalogRevisionMismatchException(message: String) : RuntimeException(message)

/** The catalog could not answer (transport, HTTP status or an unreadable body); the input is retried. */
class CatalogRevisionUnavailableException(message: String, cause: Throwable) : RuntimeException(message, cause)

/** Reads a revision's IR and signature from product-catalog. Called only by the comparator, never on the posting path. */
interface CatalogRevisionIrPort {
    /**
     * Throws [CatalogRevisionUnavailableException] when the catalog cannot answer, and
     * [CatalogRevisionMismatchException] when the body names a different revision than [revisionId].
     */
    suspend fun fetch(revisionId: String): StoredRevisionIr
}
