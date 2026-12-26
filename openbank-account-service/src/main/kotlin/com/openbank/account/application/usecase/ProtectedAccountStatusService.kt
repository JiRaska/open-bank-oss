// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.application.port.out.ClientDocumentInventoryItem
import com.openbank.account.application.port.out.ClientDocumentKind
import com.openbank.account.application.port.out.ClientDocumentRepository
import com.openbank.account.application.port.out.ClientSuppliedDocument
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.ProtectedAccountStatusReader
import com.openbank.account.application.port.out.ProtectionCandidate
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.libs.domain.error.ResourceNotFoundException
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The protection status of one account or one party. `protected` is true only for an ESTABLISHED
 * request — a pending request is reported with its status but never as protection. Deliberately
 * narrow: no debtor name, no court notice, no actor names; a badge needs nothing more.
 */
data class ProtectionStatus(
    val protected: Boolean,
    val requestId: UUID?,
    val status: ProtectedAccountRequestStatus?,
    val designatedAccountId: UUID?,
    val designatedAt: LocalDate?,
    /** The debtor asked to withdraw the request shown here and a second identity has not decided yet. */
    val withdrawalPending: Boolean = false,
    /**
     * Any request of the party is neither ESTABLISHED nor WITHDRAWN. Not derivable from [status]: an
     * ESTABLISHED request is shown first and would hide a newer one still in progress.
     */
    val requestInProgress: Boolean = false,
)

@ApplicationScoped
class ProtectedAccountStatusService(
    private val reader: ProtectedAccountStatusReader,
    private val requests: ProtectedAccountRequestRepository,
    private val documents: ClientDocumentRepository,
    @ConfigProperty(name = "openbank.protected-account.client-document-retention-days", defaultValue = "2557")
    private val retentionDays: Long,
) {
    internal var clock: Clock = Clock.systemUTC()

    suspend fun forAccount(accountId: UUID): ProtectionStatus {
        val party = reader.accountParty(accountId) ?: throw ProtectionSubjectNotFoundException.account(accountId)
        return selectForAccount(accountId, reader.requestsOfParty(party))
    }

    suspend fun forParty(partyId: UUID): ProtectionStatus {
        if (!reader.partyKnown(partyId)) throw ProtectionSubjectNotFoundException.party(partyId)
        return selectForParty(reader.requestsOfParty(partyId))
    }

    /**
     * Records a client-supplied document against an existing request. It touches nothing on the
     * request itself — status, escalation, deadlines and the court-message binding stay as they are.
     */
    suspend fun attachClientDocument(
        requestId: UUID,
        documentId: UUID,
        input: ClientDocumentInput,
        actor: String,
    ): ClientSuppliedDocument {
        requests.findById(requestId) ?: throw ProtectedAccountRequestNotFoundException(requestId)
        val content = input.content
        if (content != null) {
            require(content.isNotEmpty()) { "content must not be empty" }
            require(content.size <= MAX_CONTENT_BYTES) { "content exceeds $MAX_CONTENT_BYTES bytes" }
            require(input.contentType in ALLOWED_CONTENT_TYPES) {
                "contentType must be one of ${ALLOWED_CONTENT_TYPES.sorted()}"
            }
        } else {
            require(input.contentType == null) { "contentType is only allowed with content" }
        }
        require(input.reference.isNotBlank() && input.reference.length <= MAX_REFERENCE) {
            "reference is required (max $MAX_REFERENCE characters)"
        }
        require(input.fileName == null || (input.fileName.isNotBlank() && input.fileName.length <= MAX_FILE_NAME)) {
            "fileName must be at most $MAX_FILE_NAME characters"
        }
        val now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        val document = ClientSuppliedDocument(
            id = documentId,
            requestId = requestId,
            kind = input.kind,
            reference = input.reference,
            fileName = input.fileName,
            contentType = input.contentType,
            sizeBytes = content?.size,
            content = content,
            suppliedBy = actor,
            suppliedAt = now,
            retainUntil = now.plus(Duration.ofDays(retentionDays)),
        )
        return documents.append(document)
    }

    /** The documents handed over for an existing request, so that one of them can be erased. */
    suspend fun clientDocuments(requestId: UUID): List<ClientDocumentInventoryItem> {
        requests.findById(requestId) ?: throw ProtectedAccountRequestNotFoundException(requestId)
        return documents.inventory(requestId)
    }

    companion object {
        const val MAX_CONTENT_BYTES = 5 * 1024 * 1024
        const val MAX_REFERENCE = 128
        const val MAX_FILE_NAME = 255
        val ALLOWED_CONTENT_TYPES = setOf("application/pdf", "image/png", "image/jpeg")

        /** Everything else, including a status added later, counts as in progress. */
        private val FINAL = setOf(ProtectedAccountRequestStatus.ESTABLISHED, ProtectedAccountRequestStatus.WITHDRAWN)

        private val NONE = ProtectionStatus(false, null, null, null, null)

        /** [selectForParty]'s rule over only the requests designating [accountId]. */
        fun selectForAccount(accountId: UUID, candidates: List<ProtectionCandidate>): ProtectionStatus =
            selectForParty(candidates.filter { it.accountId == accountId })

        /**
         * ESTABLISHED (newest first) wins; otherwise the newest request still in progress; otherwise
         * nothing — a party whose only requests were withdrawn has no protection to show.
         */
        fun selectForParty(candidates: List<ProtectionCandidate>): ProtectionStatus {
            val newest = candidates.sortedByDescending { it.createdAt }
            val pick = newest.firstOrNull { it.status == ProtectedAccountRequestStatus.ESTABLISHED }
                ?: newest.firstOrNull { it.status != ProtectedAccountRequestStatus.WITHDRAWN }
            return (pick?.toStatus() ?: NONE).copy(requestInProgress = candidates.any { it.status !in FINAL })
        }

        private fun ProtectionCandidate.toStatus(): ProtectionStatus {
            val established = status == ProtectedAccountRequestStatus.ESTABLISHED
            return ProtectionStatus(
                protected = established,
                requestId = requestId,
                status = status,
                designatedAccountId = if (established) accountId else null,
                designatedAt = if (established) establishedOn else null,
                withdrawalPending = withdrawalPending,
            )
        }
    }
}

data class ClientDocumentInput(
    val kind: ClientDocumentKind,
    val reference: String,
    val fileName: String?,
    val contentType: String?,
    val content: ByteArray?,
) {
    override fun equals(other: Any?): Boolean = this === other

    override fun hashCode(): Int = System.identityHashCode(this)
}

/**
 * Its own error code per subject, so a caller can tell "account-service does not know this party"
 * from any other 404 (a missing route, a wrong path). customer-edge reads [PARTY_NOT_FOUND] as "no
 * protected account" and every other 404 as a failure; the code is pinned by its pact.
 */
class ProtectionSubjectNotFoundException private constructor(message: String, code: String) :
    ResourceNotFoundException(message, code) {
    companion object {
        const val ACCOUNT_NOT_FOUND = "PROTECTION_ACCOUNT_NOT_FOUND"
        const val PARTY_NOT_FOUND = "PROTECTION_PARTY_NOT_FOUND"

        fun account(id: UUID) = ProtectionSubjectNotFoundException("Unknown account: $id", ACCOUNT_NOT_FOUND)

        fun party(id: UUID) = ProtectionSubjectNotFoundException("Unknown party: $id", PARTY_NOT_FOUND)
    }
}
