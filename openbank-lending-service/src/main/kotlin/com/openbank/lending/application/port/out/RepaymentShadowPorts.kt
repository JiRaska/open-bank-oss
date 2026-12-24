// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.port.out

import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import io.smallrye.mutiny.Uni
import java.time.Duration
import java.util.UUID

/**
 * A captured decision, claimed by one comparator run. [attempts] counts earlier retries. [input] is null
 * when the stored row does not map back; it is still handed over, so it is finished instead of being
 * claimed again ahead of every other row for ever.
 */
data class QueuedRepaymentShadow(val id: UUID, val input: RepaymentShadowInput?, val attempts: Int)

/** What a finished comparison leaves on its row. [divergedComponents] names components, never amounts. */
data class RepaymentShadowCompletion(
    val outcome: String,
    val eraseAmounts: Boolean,
    val ruleId: String? = null,
    val divergedComponents: List<String> = emptyList(),
)

/** Lending's own decisions awaiting comparison with the product IR (ADR-0352 §6). */
interface RepaymentShadowQueuePort {
    /**
     * Stores [input] and answers whether it was new. Inside an open transaction it joins it, so the row and
     * the repayment commit or roll back together.
     */
    fun enqueue(input: RepaymentShadowInput): Uni<Boolean>

    /** Claims up to [limit] due inputs; a claim not finished within the lease is offered again. */
    suspend fun claim(limit: Int): List<QueuedRepaymentShadow>

    suspend fun complete(id: UUID, completion: RepaymentShadowCompletion)

    /** Transient failure: offered again after a back-off. */
    suspend fun retryLater(id: UUID, outcome: String)

    /**
     * Erases the amounts of up to [limit] rows captured more than [maxAge] ago. A row that is not finished is
     * closed as `FACTS_EXPIRED`; one under a live claim is left for the next run. Returns how many it erased.
     */
    suspend fun eraseExpiredFacts(maxAge: Duration, limit: Int): Int
}

/** A revision's signed product IR as the catalog published it, and as lending keeps its immutable copy. */
data class SignedRevisionIr(
    val identity: RevisionIdentity,
    val irJson: String,
    val signature: IrSignature,
    /** ADR-0403 D5: the ML-DSA-87 half of a dual-signed revision; null on a classical-only one. */
    val mlDsa: MlDsaIrSignature? = null,
)

/** Lending's immutable local copies, keyed by catalog revision id. Only verified copies are ever stored. */
interface RevisionIrCopyPort {
    suspend fun find(revisionId: UUID): SignedRevisionIr?

    /** Insert-if-absent; returns the stored copy (another pod's, if it won the race). */
    suspend fun store(copy: SignedRevisionIr): SignedRevisionIr

    /** ADR-0403 D5 cutover: the lowest revision number of [productCode] stored with an ML-DSA-87 half, or null. */
    suspend fun firstDualRevisionNumber(productCode: String): Long?
}

/** The catalog could not answer (transport, HTTP status, unreadable body); the input is retried. */
class CatalogRevisionUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The catalog answered, but not with a signed IR of the revision that was asked for. Never stored. */
class CatalogRevisionMismatchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Reads a revision's signed IR from product-catalog. Called by the comparator only, never by a repayment. */
interface CatalogRevisionIrPort {
    suspend fun fetch(revisionId: UUID): SignedRevisionIr
}
