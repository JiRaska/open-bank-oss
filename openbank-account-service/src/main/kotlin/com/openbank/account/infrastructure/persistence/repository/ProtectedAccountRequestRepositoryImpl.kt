// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountOutboxRepository
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountRequestEntity
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * The id is application-assigned, so writes go through `merge` (an assigned-id `persist` is
 * INSERT-only and fails every lifecycle transition). Row and outbox events commit together.
 */
@ApplicationScoped
class ProtectedAccountRequestRepositoryImpl(
    private val outboxRepository: AccountOutboxRepository,
    private val objectMapper: ObjectMapper,
) : ProtectedAccountRequestRepository,
    PanacheRepository<ProtectedAccountRequestEntity> {

    override suspend fun save(request: ProtectedAccountRequest, events: List<DomainEvent>): ProtectedAccountRequest =
        Panache.withTransaction {
            Panache.getSession()
                .flatMap { it.merge(ProtectedAccountRequestEntity.from(request)) }
                .call { _ ->
                    events.fold(Uni.createFrom().voidItem()) { chain, event ->
                        chain.flatMap { outboxRepository.persistInTransaction(event.toOutbox()) }
                    }
                }
        }.awaitSuspending().toDomain()

    override suspend fun findById(id: UUID): ProtectedAccountRequest? =
        Panache.withSession { find("id", id).firstResult<ProtectedAccountRequestEntity>() }
            .awaitSuspending()?.toDomain()

    override suspend fun findByAccountId(accountId: UUID): ProtectedAccountRequest? =
        Panache.withSession { find("accountId", accountId).firstResult<ProtectedAccountRequestEntity>() }
            .awaitSuspending()?.toDomain()

    override suspend fun findEstablishedByParty(partyId: UUID): List<ProtectedAccountRequest> =
        Panache.withSession {
            find(
                "partyId = ?1 and status = ?2 order by establishedOn asc",
                partyId,
                ProtectedAccountRequestStatus.ESTABLISHED,
            ).list<ProtectedAccountRequestEntity>()
        }.awaitSuspending().map { it.toDomain() }

    override suspend fun findOpenUnescalated(limit: Int): List<ProtectedAccountRequest> =
        Panache.withSession {
            find(
                "status <> ?1 and escalatedAt is null order by dueBy asc",
                ProtectedAccountRequestStatus.ESTABLISHED,
            ).page<ProtectedAccountRequestEntity>(0, limit).list<ProtectedAccountRequestEntity>()
        }.awaitSuspending().map { it.toDomain() }

    private fun DomainEvent.toOutbox() = OutboxMessage(
        aggregateId = aggregateId,
        eventType = eventType,
        payload = objectMapper.writeValueAsString(this),
        createdAt = occurredAt,
    )
}
