// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.ClientDocumentErasure
import com.openbank.account.application.port.out.ClientDocumentRepository
import com.openbank.account.application.port.out.ClientSuppliedDocument
import com.openbank.account.application.port.out.ErasureReason
import com.openbank.account.application.port.out.RetentionExpiredDocument
import com.openbank.account.domain.event.ClientDocumentErasedEvent
import com.openbank.libs.domain.error.ResourceNotFoundException
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The stored tombstone and whether this call performed the atomic erasure. */
data class ClientDocumentErasureResult(
    val document: ClientSuppliedDocument,
    /** True only when this call won the atomic transition from content to tombstone. */
    val erased: Boolean,
)

/**
 * GDPR retention and erasure of client-supplied protected-account documents. Erasure clears the
 * content, file name and reference and keeps the row as a tombstone recording who erased it, when
 * and why; nothing is ever deleted. Erasing an already-erased document is a no-op that returns the existing tombstone.
 */
@ApplicationScoped
class ClientDocumentErasureService(private val documents: ClientDocumentRepository) {
    internal var clock: Clock = Clock.systemUTC()

    /** A person's erasure: a data-subject request or a legal order, never retention. */
    suspend fun erase(
        requestId: UUID,
        documentId: UUID,
        actor: String,
        reason: ErasureReason,
    ): ClientDocumentErasureResult {
        require(reason != ErasureReason.RETENTION_EXPIRED) {
            "RETENTION_EXPIRED is recorded only by the retention sweep"
        }
        val current = documents.find(requestId, documentId)
            ?: throw ResourceNotFoundException("Unknown client document: $documentId")
        if (current.erasure != null) return ClientDocumentErasureResult(current, erased = false)
        val at = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        val erased = documents.erase(
            documentId,
            ClientDocumentErasure(at, actor, reason),
            ClientDocumentErasedEvent(
                aggregateId = documentId,
                requestId = requestId,
                actorId = actor,
                actorType = "HUMAN",
                reason = reason.name,
                occurredAt = at,
                channel = "API",
            ),
        )
        val stored = checkNotNull(documents.find(requestId, documentId))
        return ClientDocumentErasureResult(stored, erased)
    }

    /** One page of the expired work list; [asOf] is fixed per run so the list cannot grow under it. */
    suspend fun retentionExpired(
        asOf: Instant,
        limit: Int,
        after: RetentionExpiredDocument?,
    ): List<RetentionExpiredDocument> = documents.findRetentionExpired(asOf, limit, after)

    fun now(): Instant = Instant.now(clock)

    /** True when this call erased the content; false when it was already gone. */
    suspend fun eraseExpired(documentId: UUID): Boolean {
        val at = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        return documents.erase(
            documentId,
            ClientDocumentErasure(at, RETENTION_ACTOR, ErasureReason.RETENTION_EXPIRED),
            ClientDocumentErasedEvent(
                aggregateId = documentId,
                requestId = null,
                actorId = RETENTION_ACTOR,
                actorType = "SYSTEM",
                reason = ErasureReason.RETENTION_EXPIRED.name,
                occurredAt = at,
                channel = "SCHEDULER",
            ),
        )
    }

    companion object {
        const val RETENTION_ACTOR = "system:client-document-retention"
    }
}
