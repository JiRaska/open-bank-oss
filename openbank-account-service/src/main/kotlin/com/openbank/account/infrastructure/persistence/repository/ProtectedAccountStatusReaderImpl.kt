// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountOutboxRepository
import com.openbank.account.application.port.out.ClientDocumentErasure
import com.openbank.account.application.port.out.ClientDocumentInventoryItem
import com.openbank.account.application.port.out.ClientDocumentKind
import com.openbank.account.application.port.out.ClientDocumentRepository
import com.openbank.account.application.port.out.ClientSuppliedDocument
import com.openbank.account.application.port.out.ErasureReason
import com.openbank.account.application.port.out.ProtectedAccountStatusReader
import com.openbank.account.application.port.out.ProtectionCandidate
import com.openbank.account.application.port.out.RetentionExpiredDocument
import com.openbank.account.domain.event.ClientDocumentErasedEvent
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountRequestEntity
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

@ApplicationScoped
class ProtectedAccountStatusReaderImpl : ProtectedAccountStatusReader {
    override suspend fun accountParty(accountId: UUID): UUID? = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery("select a.partyId from AccountEntity a where a.id = :id", UUID::class.java)
                .setParameter("id", accountId)
                .singleResultOrNull
        }
    }.awaitSuspending()

    override suspend fun partyKnown(partyId: UUID): Boolean = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "select count(a) from AccountEntity a where a.partyId = :p",
                Long::class.javaObjectType,
            )
                .setParameter("p", partyId)
                .singleResult
                .flatMap { accounts ->
                    if (accounts > 0) {
                        io.smallrye.mutiny.Uni.createFrom().item(true)
                    } else {
                        s.createSelectionQuery(
                            "select count(r) from ProtectedAccountRequestEntity r where r.partyId = :p",
                            Long::class.javaObjectType,
                        ).setParameter("p", partyId).singleResult.map { it > 0 }
                    }
                }
        }
    }.awaitSuspending()

    override suspend fun requestsOfParty(partyId: UUID): List<ProtectionCandidate> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "from ProtectedAccountRequestEntity r where r.partyId = :p order by r.createdAt desc",
                ProtectedAccountRequestEntity::class.java,
            ).setParameter("p", partyId).resultList
        }
    }.awaitSuspending().map {
        ProtectionCandidate(
            it.id,
            it.partyId,
            it.status,
            it.accountId,
            it.establishedOn,
            it.createdAt,
            withdrawalPending = it.withdrawalRequestedBy != null && it.withdrawalConfirmedBy == null,
        )
    }
}

@ApplicationScoped
class ClientDocumentRepositoryImpl(
    private val outboxRepository: AccountOutboxRepository,
    private val objectMapper: ObjectMapper,
) : ClientDocumentRepository {
    override suspend fun append(document: ClientSuppliedDocument): ClientSuppliedDocument = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery(
                "INSERT INTO protected_account_client_documents " +
                    "(id, request_id, document_kind, reference, file_name, content_type, size_bytes, content, " +
                    "verification, supplied_by, supplied_at, retain_until) VALUES " +
                    "(:id, :request, :kind, :reference, :fileName, :contentType, :size, :content, " +
                    ":verification, :suppliedBy, :suppliedAt, :retainUntil) " +
                    "ON CONFLICT (id) DO NOTHING RETURNING id, request_id, document_kind, reference, file_name, " +
                    "content_type, size_bytes, supplied_by, supplied_at, retain_until, erased_at, erased_by, " +
                    "erasure_reason",
                Array<Any?>::class.java,
            ).setParameter("id", document.id)
                .setParameter("request", document.requestId)
                .setParameter("kind", document.kind.name)
                .setParameter("reference", document.reference)
                .setParameter("fileName", document.fileName)
                .setParameter("contentType", document.contentType)
                .setParameter("size", document.sizeBytes)
                .setParameter("content", document.content)
                .setParameter("verification", document.verification)
                .setParameter("suppliedBy", document.suppliedBy)
                .setParameter("suppliedAt", document.suppliedAt)
                .setParameter("retainUntil", document.retainUntil)
                .singleResultOrNull
                .flatMap { inserted ->
                    if (inserted != null) {
                        Uni.createFrom().item(inserted)
                    } else {
                        s.createNativeQuery(
                            "SELECT id, request_id, document_kind, reference, file_name, content_type, size_bytes, " +
                                "supplied_by, supplied_at, retain_until, erased_at, erased_by, erasure_reason " +
                                "FROM protected_account_client_documents WHERE id = :id",
                            Array<Any?>::class.java,
                        ).setParameter("id", document.id).singleResult
                    }
                }
        }
    }.awaitSuspending().toDocument()

    // Content is never loaded: a tombstone or a status read has no use for the bytes.
    override suspend fun find(requestId: UUID, documentId: UUID): ClientSuppliedDocument? = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "select d.id, d.requestId, d.documentKind, d.reference, d.fileName, d.contentType, d.sizeBytes, " +
                    "d.suppliedBy, d.suppliedAt, d.retainUntil, d.erasedAt, d.erasedBy, d.erasureReason " +
                    "from ProtectedAccountClientDocumentEntity d where d.id = :id and d.requestId = :request",
                Array<Any?>::class.java,
            ).setParameter("id", documentId).setParameter("request", requestId).singleResultOrNull
        }
    }.awaitSuspending()?.toDocument()

    override suspend fun inventory(requestId: UUID): List<ClientDocumentInventoryItem> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "select d.id, d.documentKind, d.suppliedAt, d.erasedAt from ProtectedAccountClientDocumentEntity d " +
                    "where d.requestId = :request order by d.suppliedAt, d.id",
                Array<Any?>::class.java,
            ).setParameter("request", requestId).resultList
        }
    }.awaitSuspending().map { row ->
        ClientDocumentInventoryItem(
            id = row[InventoryCol.ID] as UUID,
            kind = ClientDocumentKind.valueOf(row[InventoryCol.KIND] as String),
            suppliedAt = row[InventoryCol.SUPPLIED_AT].asInstant()!!,
            erasedAt = row[InventoryCol.ERASED_AT].asInstant(),
        )
    }

    override suspend fun erase(
        documentId: UUID,
        erasure: ClientDocumentErasure,
        event: ClientDocumentErasedEvent,
    ): Boolean = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<Any>(
                "UPDATE protected_account_client_documents SET content = NULL, file_name = NULL, " +
                    "reference = :erasedReference, erased_at = :at, erased_by = :by, " +
                    "erasure_reason = :reason WHERE id = :id AND erased_at IS NULL " +
                    "AND (:reason <> 'RETENTION_EXPIRED' OR retain_until < :at)",
            ).setParameter("at", erasure.at)
                .setParameter("by", erasure.by)
                .setParameter("erasedReference", ClientDocumentErasure.ERASED_REFERENCE)
                .setParameter("reason", erasure.reason.name)
                .setParameter("id", documentId)
                .executeUpdate()
        }.flatMap { updated ->
            if (updated == 0) {
                Uni.createFrom().item(false)
            } else {
                outboxRepository.persistInTransaction(
                    OutboxMessage(
                        eventId = event.eventId,
                        aggregateId = event.aggregateId,
                        eventType = event.eventType,
                        payload = objectMapper.writeValueAsString(event),
                        createdAt = erasure.at,
                    ),
                ).replaceWith(true)
            }
        }
    }.awaitSuspending()

    override suspend fun findRetentionExpired(
        now: Instant,
        limit: Int,
        after: RetentionExpiredDocument?,
    ): List<RetentionExpiredDocument> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            val keyset = if (after == null) {
                ""
            } else {
                "and (d.retainUntil > :afterTime or (d.retainUntil = :afterTime and d.id > :afterId)) "
            }
            val query = s.createSelectionQuery(
                "select d.id, d.retainUntil from ProtectedAccountClientDocumentEntity d " +
                    "where d.erasedAt is null and d.retainUntil < :now ${keyset}order by d.retainUntil, d.id",
                Array<Any?>::class.java,
            ).setParameter("now", now).setMaxResults(limit)
            if (after != null) {
                query.setParameter("afterTime", after.retainUntil).setParameter("afterId", after.id)
            }
            query.resultList
        }
    }.awaitSuspending().map { RetentionExpiredDocument(it[0] as UUID, it[1] as Instant) }
}

/** Column positions of the [ClientDocumentRepositoryImpl.inventory] projection. */
private object InventoryCol {
    const val ID = 0
    const val KIND = 1
    const val SUPPLIED_AT = 2
    const val ERASED_AT = 3
}

/** Column positions of the [ClientDocumentRepositoryImpl.find] projection. */
private object Col {
    const val ID = 0
    const val REQUEST = 1
    const val KIND = 2
    const val REFERENCE = 3
    const val FILE_NAME = 4
    const val CONTENT_TYPE = 5
    const val SIZE = 6
    const val SUPPLIED_BY = 7
    const val SUPPLIED_AT = 8
    const val RETAIN_UNTIL = 9
    const val ERASED_AT = 10
    const val ERASED_BY = 11
    const val ERASURE_REASON = 12
}

private fun Array<Any?>.toDocument(): ClientSuppliedDocument {
    val erasedAt = this[Col.ERASED_AT].asInstant()
    return ClientSuppliedDocument(
        id = this[Col.ID] as UUID,
        requestId = this[Col.REQUEST] as UUID,
        kind = ClientDocumentKind.valueOf(this[Col.KIND] as String),
        reference = this[Col.REFERENCE] as String,
        fileName = this[Col.FILE_NAME] as? String,
        contentType = this[Col.CONTENT_TYPE] as? String,
        sizeBytes = this[Col.SIZE] as? Int,
        content = null,
        suppliedBy = this[Col.SUPPLIED_BY] as String,
        suppliedAt = this[Col.SUPPLIED_AT].asInstant()!!,
        retainUntil = this[Col.RETAIN_UNTIL].asInstant()!!,
        erasure = erasedAt?.let {
            ClientDocumentErasure(
                it,
                this[Col.ERASED_BY] as String,
                ErasureReason.valueOf(this[Col.ERASURE_REASON] as String),
            )
        },
    )
}

private fun Any?.asInstant(): Instant? = when (this) {
    null -> null
    is Instant -> this
    is OffsetDateTime -> toInstant()
    else -> error("Unsupported timestamp type: ${this::class.qualifiedName}")
}
