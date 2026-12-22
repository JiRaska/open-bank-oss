// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import java.util.UUID

/**
 * A queued opening, claimed by one comparator run. [attempts] counts earlier retries. [claimToken] fences
 * every later write: once another claimer has reclaimed the row, this claim's writes affect nothing.
 */
data class QueuedShadowInput(val id: UUID, val accountId: UUID, val attempts: Int, val claimToken: UUID = UUID(0, 0))

/** What a completed comparison leaves on its queue row: the outcome and the rule it concerns, if any. */
data class ShadowCompletion(val outcome: String, val ruleId: String? = null)

/**
 * The account opening shadow's queue (ADR-0352 §6). Nothing is written in the opening transaction:
 * [intake] enqueues committed, pinned `accounts` rows that have no queue row yet, so the shadow cannot
 * slow, fail or roll back an opening, and a rolled-back opening leaves no row to enqueue.
 */
interface ProductShadowQueuePort {
    /** Enqueues up to [limit] pinned accounts opened within the last [lookbackDays]; returns how many. */
    suspend fun intake(lookbackDays: Long, limit: Int): Int

    /**
     * Claims up to [limit] due inputs. A claim not completed within the lease is offered again with its
     * [QueuedShadowInput.attempts] increased, so a row that keeps killing its claimer is eventually exhausted.
     */
    suspend fun claim(limit: Int): List<QueuedShadowInput>

    /**
     * Renews the lease of a claimed row just before it is processed, so the lease bounds ONE item, not a
     * batch. False when the row is no longer held by [item]'s claim (reclaimed, or already done).
     */
    suspend fun touch(item: QueuedShadowInput): Boolean

    /** False, and nothing written, when the row is no longer held by [item]'s claim. */
    suspend fun complete(item: QueuedShadowInput, completion: ShadowCompletion): Boolean

    /** Transient failure: offered again after a back-off. False, and nothing written, when the claim was lost. */
    suspend fun retryLater(item: QueuedShadowInput, outcome: String): Boolean

    /** Deletes completed rows older than [retentionDays]; returns how many. */
    suspend fun purgeDone(retentionDays: Long): Int
}

/** Reads the committed opening a queue input points at, with its ADR-0341 revision pin. */
interface ShadowLegacySourcePort {
    /** Null when the account no longer exists or carries no pin. */
    suspend fun load(accountId: UUID): ShadowLegacyOpening?
}

/**
 * A pinned revision's product IR as account keeps it locally (ADR-0352 §6: the consumer's own immutable
 * copy). [irJson] and [signature] are null when the revision carries no IR. [identity] is the full signed
 * envelope identity the catalog reported, null when incomplete (never trusted). [contentHash] is the
 * catalog content hash, matched against the hash recorded on the account's pin.
 */
data class StoredRevisionIr(
    val revisionId: String,
    val hasIr: Boolean,
    val revisionHash: String?,
    val irJson: String?,
    val signature: IrSignature?,
    val identity: RevisionIdentity? = null,
    val contentHash: String? = null,
    /** ADR-0403 D5: the ML-DSA-87 half of a dual-signed revision; null on a classical-only one. */
    val mlDsa: com.openbank.libs.productrevision.MlDsaIrSignature? = null,
)

/** Account's immutable local copies of revision IR, keyed by catalog revision id. */
interface RevisionIrCopyPort {
    suspend fun find(revisionId: String): StoredRevisionIr?

    /** Insert-if-absent; returns the stored copy (another pod's, if it won the race). */
    suspend fun store(copy: StoredRevisionIr): StoredRevisionIr

    /**
     * ADR-0403 D5 cutover: the lowest revision number of [productCode] stored with an ML-DSA-87 half, or null.
     * Only verified copies are stored, so every later revision of the product must carry a half too.
     */
    suspend fun firstDualRevisionNumber(productCode: String): Long?
}

/** The catalog answered with a revision other than the one asked for. Never stored, never retried. */
class CatalogRevisionMismatchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The catalog does not know the revision (HTTP 404): permanent, completed rather than retried. */
class CatalogRevisionNotFoundException(message: String) : RuntimeException(message)

class CatalogRevisionUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Reads a revision's IR and signature from product-catalog. Called only by the comparator, never on the opening path. */
interface CatalogRevisionIrPort {
    /**
     * Throws [CatalogRevisionNotFoundException] for an unknown revision and [CatalogRevisionUnavailableException]
     * when the catalog cannot answer.
     */
    suspend fun fetch(revisionId: String): StoredRevisionIr
}
