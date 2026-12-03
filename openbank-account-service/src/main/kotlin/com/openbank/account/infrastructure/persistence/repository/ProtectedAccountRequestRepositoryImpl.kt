// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountOutboxRepository
import com.openbank.account.application.port.out.AccountSnapshot
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.ProtectedAccountTransition
import com.openbank.account.application.port.out.TransitionContext
import com.openbank.account.application.usecase.ProtectedAccountRequestNotFoundException
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.infrastructure.persistence.entity.AccountEntity
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountRequestEntity
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import org.hibernate.reactive.mutiny.Mutiny.Session
import java.util.UUID

/**
 * Every lifecycle change goes through [transition]: the row is read `FOR UPDATE` (so two writers
 * on one request serialise and the second sees the first's status), the entity carries `@Version`
 * (a write from a stale copy fails rather than overwriting), and establishment additionally takes a
 * transaction-scoped advisory lock on the debtor, so the "does this debtor already have a protected
 * account?" read cannot race another establishment for the same debtor. Row and outbox events
 * commit together. The id is application-assigned, hence `merge`, never an INSERT-only `persist`.
 */
@ApplicationScoped
class ProtectedAccountRequestRepositoryImpl(
    private val outboxRepository: AccountOutboxRepository,
    private val objectMapper: ObjectMapper,
) : ProtectedAccountRequestRepository,
    PanacheRepository<ProtectedAccountRequestEntity> {

    override suspend fun create(request: ProtectedAccountRequest, events: List<DomainEvent>): ProtectedAccountRequest =
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.persist(ProtectedAccountRequestEntity.from(request))
                    .call { _ -> writeEvents(events) }
            }
        }.awaitSuspending().let { request }

    override suspend fun transition(
        id: UUID,
        serializeDebtor: Boolean,
        loadProposedAccount: Boolean,
        transition: ProtectedAccountTransition,
    ): ProtectedAccountRequest = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.find(ProtectedAccountRequestEntity::class.java, id, LockModeType.PESSIMISTIC_WRITE)
                .onItem().ifNull().failWith { ProtectedAccountRequestNotFoundException(id) }
                .flatMap { entity ->
                    val current = entity.toDomain()
                    val other = if (serializeDebtor) otherEstablished(session, current) else Uni.createFrom().nullItem()
                    val account = current.proposedAccountId?.takeIf { loadProposedAccount }
                        ?.let { proposedAccount(session, it) } ?: Uni.createFrom().nullItem()
                    other.flatMap { otherAccount ->
                        account.map { TransitionContext(otherAccount, it) }
                    }.flatMap { context ->
                        val change = transition.apply(current, context)
                        if (change == null) {
                            Uni.createFrom().item(current)
                        } else {
                            check(change.request.id == id) { "a transition cannot change the request id" }
                            copyInto(entity, change.request)
                            session.flush()
                                .call { _ -> writeEvents(change.events) }
                                .map { entity.toDomain() }
                        }
                    }
                }
        }
    }.awaitSuspending()

    private fun otherEstablished(session: Session, current: ProtectedAccountRequest): Uni<UUID?> =
        session.createNativeQuery<Any>("SELECT pg_advisory_xact_lock(hashtextextended(:party, 304))")
            .setParameter("party", current.partyId.toString())
            .singleResult
            .flatMap {
                session.createSelectionQuery(
                    "select r.accountId from ProtectedAccountRequestEntity r " +
                        "where r.partyId = :party and r.status = :status and r.id <> :id order by r.establishedOn asc",
                    UUID::class.java,
                ).setParameter("party", current.partyId)
                    .setParameter("status", ProtectedAccountRequestStatus.ESTABLISHED)
                    .setParameter("id", current.id)
                    .setMaxResults(1)
                    .singleResultOrNull
            }

    /** Re-read the proposed account FOR SHARE, so it cannot change under the approving transaction. */
    private fun proposedAccount(session: Session, accountId: UUID): Uni<AccountSnapshot?> =
        session.find(AccountEntity::class.java, accountId, LockModeType.PESSIMISTIC_READ)
            .map { e -> e?.let { AccountSnapshot(it.id, it.partyId, AccountStatus.valueOf(it.status)) } }

    override suspend fun findById(id: UUID): ProtectedAccountRequest? =
        Panache.withSession { find("id", id).firstResult<ProtectedAccountRequestEntity>() }
            .awaitSuspending()?.toDomain()

    override suspend fun findByAccountId(accountId: UUID): ProtectedAccountRequest? = Panache.withSession {
        find("accountId = ?1 or proposedAccountId = ?1", accountId).firstResult<ProtectedAccountRequestEntity>()
    }.awaitSuspending()?.toDomain()

    override suspend fun findOpenUnescalatedIds(limit: Int): List<UUID> = Panache.withSession {
        find(
            "status <> ?1 and escalatedAt is null order by dueBy asc",
            ProtectedAccountRequestStatus.ESTABLISHED,
        ).page<ProtectedAccountRequestEntity>(0, limit).list<ProtectedAccountRequestEntity>()
    }.awaitSuspending().map { it.id }

    private fun writeEvents(events: List<DomainEvent>): Uni<Void> =
        events.fold(Uni.createFrom().voidItem()) { chain, event ->
            chain.flatMap { outboxRepository.persistInTransaction(event.toOutbox()) }
        }

    /** Copy domain state onto the MANAGED entity, keeping its version so `@Version` checks it. */
    private fun copyInto(entity: ProtectedAccountRequestEntity, d: ProtectedAccountRequest) {
        val fresh = ProtectedAccountRequestEntity.from(d)
        entity.status = fresh.status
        entity.operationalDueBy = fresh.operationalDueBy
        entity.courtNoticeReference = fresh.courtNoticeReference
        entity.courtNoticeReceivedOn = fresh.courtNoticeReceivedOn
        entity.courtNoticeDesignatedAccountId = fresh.courtNoticeDesignatedAccountId
        entity.accountId = fresh.accountId
        entity.establishedOn = fresh.establishedOn
        entity.duplicateOfAccountId = fresh.duplicateOfAccountId
        entity.courtsNotifyBy = fresh.courtsNotifyBy
        entity.escalationReason = fresh.escalationReason
        entity.escalatedAt = fresh.escalatedAt
        entity.proposedAccountId = fresh.proposedAccountId
        entity.proposedBy = fresh.proposedBy
        entity.approvedBy = fresh.approvedBy
        entity.enforcementExceptionApplied = fresh.enforcementExceptionApplied
        entity.courtNoticeRecordedBy = fresh.courtNoticeRecordedBy
        entity.courtNoticeSourceMessageId = fresh.courtNoticeSourceMessageId
    }

    private fun DomainEvent.toOutbox() = OutboxMessage(
        aggregateId = aggregateId,
        eventType = eventType,
        payload = objectMapper.writeValueAsString(this),
        createdAt = occurredAt,
    )
}
