// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountOutboxRepository
import com.openbank.account.application.port.out.ProtectedAccountRequestRepository
import com.openbank.account.application.port.out.ProtectedAccountTransition
import com.openbank.account.application.usecase.AccountNotFoundException
import com.openbank.account.application.usecase.ProtectedAccountRequestNotFoundException
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequest
import com.openbank.account.domain.model.protectedaccount.ProtectedAccountRequestStatus
import com.openbank.account.domain.model.protectedaccount.RedesignationStatus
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
import java.time.LocalDate
import java.util.UUID

/**
 * Every lifecycle change goes through [transition]: the row is read `FOR UPDATE` (so two writers
 * on one request serialise and the second sees the first's status), an optional designated account
 * is then locked and revalidated in the same transaction (request row before account row), the
 * entity carries `@Version` (a write from a stale copy fails rather than overwriting), and
 * establishment additionally takes a transaction-scoped advisory lock on the debtor, so the "does
 * this debtor already have a protected account?" read cannot race another establishment for the
 * same debtor. Row and outbox events commit together. The id is application-assigned, hence `merge`,
 * never an INSERT-only `persist`.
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
        requiredOpenAccountId: UUID?,
        transition: ProtectedAccountTransition,
    ): ProtectedAccountRequest = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.find(ProtectedAccountRequestEntity::class.java, id, LockModeType.PESSIMISTIC_WRITE)
                .onItem().ifNull().failWith { ProtectedAccountRequestNotFoundException(id) }
                .flatMap { entity ->
                    val current = entity.toDomain()
                    val openAccount =
                        if (requiredOpenAccountId == null) {
                            Uni.createFrom().voidItem()
                        } else {
                            session.find(
                                AccountEntity::class.java,
                                requiredOpenAccountId,
                                LockModeType.PESSIMISTIC_WRITE,
                            ).onItem().ifNull().failWith {
                                AccountNotFoundException("Account not found: $requiredOpenAccountId")
                            }.invoke { account ->
                                if (account.partyId != current.partyId) {
                                    throw AccountNotFoundException("Account not found: $requiredOpenAccountId")
                                }
                                check(account.status != AccountStatus.CLOSED.name) {
                                    "the designated account is closed"
                                }
                            }.replaceWithVoid()
                        }
                    openAccount.flatMap {
                        val other =
                            if (serializeDebtor) {
                                otherEstablished(session, current)
                            } else {
                                Uni.createFrom().nullItem()
                            }
                        other.flatMap { otherAccount ->
                            val change = transition.apply(current, otherAccount)
                            if (change == null) {
                                Uni.createFrom().item(current)
                            } else {
                                check(change.request.id == id) { "a transition cannot change the request id" }
                                entity.copyFrom(change.request)
                                session.flush()
                                    .call { _ -> writeEvents(change.events) }
                                    .map { entity.toDomain() }
                            }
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

    override suspend fun findById(id: UUID): ProtectedAccountRequest? =
        Panache.withSession { find("id", id).firstResult<ProtectedAccountRequestEntity>() }
            .awaitSuspending()?.toDomain()

    override suspend fun findIdBySourceMessage(sourceMessageId: String): UUID? = Panache.withSession {
        find("noticeSourceMessageId", sourceMessageId).firstResult<ProtectedAccountRequestEntity>()
    }.awaitSuspending()?.id

    override suspend fun findOverdueIds(today: LocalDate, limit: Int, excluded: Set<UUID>): List<UUID> =
        Panache.withSession {
            val exclusion = if (excluded.isEmpty()) "" else " and id not in :excluded"
            val params = mutableMapOf<String, Any>(
                "finished" to listOf(
                    ProtectedAccountRequestStatus.ESTABLISHED,
                    ProtectedAccountRequestStatus.WITHDRAWN,
                ),
                "awaiting" to ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE,
                "today" to today,
            )
            if (excluded.isNotEmpty()) params["excluded"] = excluded
            find(
                "escalatedAt is null and status not in :finished and " +
                    "((status = :awaiting and dueBy < :today) or (status <> :awaiting and operationalDueBy < :today))" +
                    exclusion + " order by operationalDueBy asc",
                params,
            ).page<ProtectedAccountRequestEntity>(0, limit).list<ProtectedAccountRequestEntity>()
        }.awaitSuspending().map { it.id }

    override suspend fun findOverdueRedesignationIds(today: LocalDate, limit: Int, excluded: Set<UUID>): List<UUID> =
        Panache.withSession {
            val exclusion = if (excluded.isEmpty()) "" else " and id not in :excluded"
            val params = mutableMapOf<String, Any>("open" to OPEN_REDESIGNATION, "today" to today)
            if (excluded.isNotEmpty()) params["excluded"] = excluded
            find(
                "redesignationEscalatedAt is null and redesignationStatus in :open and redesignationDueBy < :today" +
                    exclusion + " order by redesignationDueBy asc",
                params,
            ).page<ProtectedAccountRequestEntity>(0, limit).list<ProtectedAccountRequestEntity>()
        }.awaitSuspending().map { it.id }

    override suspend fun list(
        status: ProtectedAccountRequestStatus?,
        overdue: Boolean?,
        today: LocalDate,
        page: Int,
        size: Int,
    ): List<ProtectedAccountRequest> = Panache.withSession {
        val clauses = mutableListOf<String>()
        val params = mutableMapOf<String, Any>()
        if (status != null) {
            clauses += "status = :status"
            params["status"] = status
        }
        if (overdue != null) {
            clauses += if (overdue) "($OVERDUE)" else "not ($OVERDUE)"
            params["finished"] = FINISHED
            params["awaiting"] = ProtectedAccountRequestStatus.AWAITING_COURT_NOTICE
            params["openCycle"] = OPEN_REDESIGNATION
            params["today"] = today
        }
        val where = if (clauses.isEmpty()) "1 = 1" else clauses.joinToString(" and ")
        find("$where order by createdAt desc, id asc", params)
            .range<ProtectedAccountRequestEntity>(page * size, page * size + size)
            .list<ProtectedAccountRequestEntity>()
    }.awaitSuspending().map { it.toDomain() }

    private fun writeEvents(events: List<DomainEvent>): Uni<Void> =
        events.fold(Uni.createFrom().voidItem()) { chain, event ->
            chain.flatMap { outboxRepository.persistInTransaction(event.toOutbox()) }
        }

    private companion object {
        val FINISHED = listOf(ProtectedAccountRequestStatus.ESTABLISHED, ProtectedAccountRequestStatus.WITHDRAWN)
        val OPEN_REDESIGNATION = listOf(RedesignationStatus.REQUESTED, RedesignationStatus.DESIGNATED)

        /**
         * Mirrors `ProtectedAccountRequest.overdueOn`: escalated or past a running deadline. Each
         * nullable branch is guarded explicitly so `not (...)` never meets SQL three-valued NULL.
         */
        const val OVERDUE =
            "(status not in :finished and (escalatedAt is not null " +
                "or (status = :awaiting and dueBy < :today) or (status <> :awaiting and operationalDueBy < :today))) " +
                "or (redesignationStatus is not null and redesignationStatus in :openCycle " +
                "and (redesignationEscalatedAt is not null or redesignationDueBy < :today))"
    }

    private fun DomainEvent.toOutbox() = OutboxMessage(
        aggregateId = aggregateId,
        eventType = eventType,
        payload = objectMapper.writeValueAsString(this),
        createdAt = occurredAt,
    )
}
