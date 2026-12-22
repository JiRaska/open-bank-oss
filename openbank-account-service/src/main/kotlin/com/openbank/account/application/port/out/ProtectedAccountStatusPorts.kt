// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.event.ClientDocumentErasedEvent
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The minimum a status read needs from one protected-account request — no debtor name, no notice. */
data class ProtectionCandidate(
    val requestId: UUID,
    val partyId: UUID,
    val status: ProtectedAccountRequestStatus,
    val accountId: UUID?,
    val establishedOn: LocalDate?,
    val createdAt: Instant,
    /** A withdrawal was recorded and is neither confirmed nor declined. */
    val withdrawalPending: Boolean = false,
)

/** Read-only view over protected-account requests for the per-account / per-party status read. */
interface ProtectedAccountStatusReader {
    /** The owning party of [accountId], or null when account-service holds no such account. */
    suspend fun accountParty(accountId: UUID): UUID?

    /** Whether account-service knows [partyId] at all: an account or a protected-account request. */
    suspend fun partyKnown(partyId: UUID): Boolean

    /** Every request of [partyId], newest first. */
    suspend fun requestsOfParty(partyId: UUID): List<ProtectionCandidate>
}

/**
 * A document the client handed to front-line staff (e.g. a copy of a court letter). Always
 * UNVERIFIED: it is evidence that something was handed over, never the court's notice itself —
 * legal still records and verifies the real notice through its own route. The
 * SHA-256 of the content is computed by the database (generated column).
 */
data class ClientSuppliedDocument(
    val id: UUID,
    val requestId: UUID,
    val kind: ClientDocumentKind,
    val reference: String,
    val fileName: String?,
    val contentType: String?,
    val sizeBytes: Int?,
    val content: ByteArray?,
    val suppliedBy: String,
    val suppliedAt: Instant,
    /** Past this the retention sweep erases the content (row kept as a tombstone). */
    val retainUntil: Instant,
    val erasure: ClientDocumentErasure? = null,
) {
    val verification: String get() = UNVERIFIED

    companion object {
        const val UNVERIFIED = "UNVERIFIED"
    }

    override fun equals(other: Any?): Boolean = other is ClientSuppliedDocument && other.id == id

    override fun hashCode(): Int = id.hashCode()
}

/**
 * Content and file name nulled, the free-text reference replaced by [ERASED_REFERENCE] (either may
 * name a person); the row stays as evidence of the hand-over and of the erasure itself.
 */
data class ClientDocumentErasure(val at: Instant, val by: String, val reason: ErasureReason) {
    companion object {
        /** The only reference a tombstone may carry; V48's trigger and CHECK hold the same literal. */
        const val ERASED_REFERENCE = "ERASED"
    }
}

/** Position in the retention work list, ordered by [retainUntil] then [id]. */
data class RetentionExpiredDocument(val id: UUID, val retainUntil: Instant)

enum class ErasureReason { RETENTION_EXPIRED, DATA_SUBJECT_REQUEST, LEGAL_ORDER }

enum class ClientDocumentKind { COURT_LETTER_COPY, DEBTOR_REQUEST_COPY, IDENTITY_DOCUMENT, OTHER }

/** What an eraser needs to pick a document: deliberately no reference, file name or content. */
data class ClientDocumentInventoryItem(
    val id: UUID,
    val kind: ClientDocumentKind,
    val suppliedAt: Instant,
    val erasedAt: Instant?,
)

/**
 * Insert-only store with one exception: erasure clears the content, file name and reference and
 * records who, when and why (V48 trigger refuses every other UPDATE and all DELETEs).
 */
interface ClientDocumentRepository {
    suspend fun append(document: ClientSuppliedDocument): ClientSuppliedDocument

    /** The document [documentId] of request [requestId], content excluded; null when absent. */
    suspend fun find(requestId: UUID, documentId: UUID): ClientSuppliedDocument?

    /** Every document of request [requestId], tombstones included, oldest first. */
    suspend fun inventory(requestId: UUID): List<ClientDocumentInventoryItem>

    /** Erase and durably audit one atomic winner; false for an absent row or an existing tombstone. */
    suspend fun erase(documentId: UUID, erasure: ClientDocumentErasure, event: ClientDocumentErasedEvent): Boolean

    /**
     * Unerased documents whose retention ended before [now], oldest first, at most [limit],
     * strictly after [after] (keyset). Passing the last row of a page moves on past rows whose
     * erasure failed, which would otherwise head every page.
     */
    suspend fun findRetentionExpired(
        now: Instant,
        limit: Int,
        after: RetentionExpiredDocument?,
    ): List<RetentionExpiredDocument>
}
