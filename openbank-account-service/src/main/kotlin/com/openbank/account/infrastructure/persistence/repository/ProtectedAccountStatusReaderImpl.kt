// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountOutboxRepository
import com.openbank.account.application.port.out.ClientDocumentErasure
import com.openbank.account.application.port.out.ClientDocumentKind
import com.openbank.account.application.port.out.ClientDocumentRepository
import com.openbank.account.application.port.out.ClientSuppliedDocument
import com.openbank.account.application.port.out.ErasureReason
import com.openbank.account.application.port.out.ProtectedAccountStatusReader
import com.openbank.account.application.port.out.ProtectionCandidate
import com.openbank.account.domain.event.ClientDocumentErasedEvent
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountClientDocumentEntity
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountRequestEntity
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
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
        ProtectionCandidate(it.id, it.partyId, it.status, it.accountId, it.establishedOn, it.createdAt)
    }
}

@ApplicationScoped
class ClientDocumentRepositoryImpl(
    private val outboxRepository: AccountOutboxRepository,
    private val objectMapper: ObjectMapper,
) : ClientDocumentRepository {
    override suspend fun append(document: ClientSuppliedDocument) {
        Panache.withTransaction {
            Panache.getSession().flatMap { s -> s.persist(ProtectedAccountClientDocumentEntity.from(document)) }
        }.awaitSuspending()
    }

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

    override suspend fun erase(
        documentId: UUID,
        erasure: ClientDocumentErasure,
        event: ClientDocumentErasedEvent,
    ): Boolean = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<Any>(
                "UPDATE protected_account_client_documents SET content = NULL, erased_at = :at, erased_by = :by, " +
                    "erasure_reason = :reason WHERE id = :id AND erased_at IS NULL " +
                    "AND (:reason <> 'RETENTION_EXPIRED' OR retain_until < :at)",
            ).setParameter("at", erasure.at)
                .setParameter("by", erasure.by)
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

    override suspend fun findRetentionExpired(now: Instant, limit: Int): List<UUID> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "select d.id from ProtectedAccountClientDocumentEntity d " +
                    "where d.erasedAt is null and d.retainUntil < :now order by d.retainUntil",
                UUID::class.java,
            ).setParameter("now", now).setMaxResults(limit).resultList
        }
    }.awaitSuspending()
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
    val erasedAt = this[Col.ERASED_AT] as? Instant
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
        suppliedAt = this[Col.SUPPLIED_AT] as Instant,
        retainUntil = this[Col.RETAIN_UNTIL] as Instant,
        erasure = erasedAt?.let {
            ClientDocumentErasure(
                it,
                this[Col.ERASED_BY] as String,
                ErasureReason.valueOf(this[Col.ERASURE_REASON] as String),
            )
        },
    )
}
