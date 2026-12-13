// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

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
) {
    val verification: String get() = UNVERIFIED

    companion object {
        const val UNVERIFIED = "UNVERIFIED"
    }

    override fun equals(other: Any?): Boolean = other is ClientSuppliedDocument && other.id == id

    override fun hashCode(): Int = id.hashCode()
}

enum class ClientDocumentKind { COURT_LETTER_COPY, DEBTOR_REQUEST_COPY, IDENTITY_DOCUMENT, OTHER }

/** Append-only store: insert, never update or delete (the table refuses both). */
fun interface ClientDocumentRepository {
    suspend fun append(document: ClientSuppliedDocument)
}
