// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.persistence.repository

import com.openbank.swift.application.port.out.SwiftBookingWrites
import com.openbank.swift.application.port.out.SwiftOutboxMessage
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftStatus
import com.openbank.swift.infrastructure.persistence.entity.SwiftMessageEntity
import com.openbank.swift.infrastructure.persistence.mapper.applyUpdate
import com.openbank.swift.infrastructure.persistence.mapper.toDomain
import com.openbank.swift.infrastructure.persistence.mapper.toEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.util.UUID

@ApplicationScoped
class SwiftRepositoryImpl(
    private val outboxRepoImpl: SwiftOutboxRepositoryImpl,
    private val bookingWrites: SwiftBookingWritesImpl,
) : SwiftRepository,
    SwiftBookingWrites by bookingWrites,
    PanacheRepository<SwiftMessageEntity> {
    override suspend fun save(msg: SwiftMessage, standingCheckAt: Instant?): SwiftMessage = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            mergeOrInsert(session, msg).flatMap { entity ->
                // Strict booking request binding must receive actual persisted timestamp precision.
                session.flush()
                    .flatMap { session.scheduleStandingCheck(msg.id, standingCheckAt) }
                    .flatMap { session.refresh(entity) }
                    .map { entity.toDomain() }
            }
        }
    }.awaitSuspending()

    override suspend fun decideByOperator(
        msg: SwiftMessage,
        from: SwiftStatus,
        outbox: SwiftOutboxMessage,
    ): SwiftMessage = writeOperatorDecision(msg, from, outbox, outboxRepoImpl)

    override suspend fun saveWithOutbox(msg: SwiftMessage, outbox: SwiftOutboxMessage): SwiftMessage =
        Panache.withTransaction {
            Panache.getSession()
                .flatMap { session -> mergeOrInsert(session, msg) }
                .flatMap { entity -> outboxRepoImpl.persistWithinCurrentTransaction(outbox).replaceWith(entity) }
        }.awaitSuspending().toDomain()
    override suspend fun findById(id: UUID) =
        Panache.withSession { find("id", id).firstResult() }.awaitSuspending()?.toDomain()
    override suspend fun findByIdempotencyKey(key: String) =
        Panache.withSession { find("idempotencyKey", key).firstResult() }.awaitSuspending()?.toDomain()
    override suspend fun listAllMessages() = Panache.withSession { listAll() }.awaitSuspending().map { it.toDomain() }
    override suspend fun findByStatus(status: SwiftStatus) =
        Panache.withSession { find("status", status).list() }.awaitSuspending().map { it.toDomain() }

    /**
     * Also ends the debtor standing retry (#15724), so a message whose claim is later cleared is held
     * and not picked up by that sweep.
     */
    override suspend fun claimSchemeDispatch(id: UUID, dispatchedAt: Instant): Boolean = Panache.withTransaction {
        Panache.getSession().chain { session ->
            session.createNativeMutationQuery(CLAIM_SQL)
                .setParameter("dispatchedAt", dispatchedAt)
                .setParameter("id", id)
                .executeUpdate()
        }
    }.awaitSuspending() == 1

    override suspend fun rejectUndispatched(msg: SwiftMessage, outbox: SwiftOutboxMessage): SwiftMessage =
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.createNativeMutationQuery(REJECT_SQL)
                    .setParameter("reason", msg.rejectionReason)
                    .setParameter("updatedAt", msg.updatedAt)
                    .setParameter("id", msg.id)
                    .executeUpdate()
                    .chain { updated ->
                        if (updated == 1) {
                            outboxRepoImpl.persistWithinCurrentTransaction(outbox).replaceWith(updated)
                        } else {
                            Uni.createFrom().item(updated)
                        }
                    }
                    .chain { _ -> session.find(SwiftMessageEntity::class.java, msg.id) }
            }
        }.awaitSuspending()?.toDomain() ?: error("SWIFT message not found: ${msg.id}")

    override suspend fun clearSchemeDispatch(id: UUID) {
        Panache.withTransaction {
            update("schemeDispatchedAt = null where id = ?1", id)
        }.awaitSuspending()
    }

    private companion object {
        const val UNSENT = "id = :id AND scheme_dispatched_at IS NULL AND status = 'VALIDATED'"

        const val CLAIM_SQL = "UPDATE swift_messages SET scheme_dispatched_at = :dispatchedAt, " +
            "debtor_standing_next_at = NULL WHERE $UNSENT"

        const val REJECT_SQL = "UPDATE swift_messages SET status = 'REJECTED', rejection_reason = :reason, " +
            "updated_at = :updatedAt, debtor_standing_next_at = NULL, version = version + 1 WHERE $UNSENT"
    }
}

private const val SCHEDULE_SQL = "UPDATE swift_messages SET debtor_standing_next_at = :at " +
    "WHERE id = :id AND scheme_dispatched_at IS NULL AND status = 'VALIDATED'"

private fun Mutiny.Session.scheduleStandingCheck(id: UUID, at: Instant?): Uni<Int> = if (at == null) {
    Uni.createFrom().item(0)
} else {
    createNativeMutationQuery(SCHEDULE_SQL).setParameter("at", at).setParameter("id", id).executeUpdate()
}

private fun mergeOrInsert(session: Mutiny.Session, msg: SwiftMessage): Uni<SwiftMessageEntity> =
    session.find(SwiftMessageEntity::class.java, msg.id).flatMap { existing ->
        if (existing != null) {
            if (isUntrackedBookingWrite(existing, msg)) {
                existing.bookingClockCovered = false
            }
            existing.applyUpdate(msg)
            Uni.createFrom().item(existing)
        } else {
            session.merge(msg.toEntity().also { it.bookingClockCovered = msg.status == SwiftStatus.VALIDATED })
        }
    }
