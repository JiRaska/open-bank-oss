// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.persistence.repository

import com.openbank.notification.domain.model.NotificationChannel
import com.openbank.notification.domain.model.NotificationOutcome
import com.openbank.notification.infrastructure.persistence.entity.NotificationEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

@ApplicationScoped
@Suppress("TooManyFunctions") // query methods per read/write path; grows with notification features
class NotificationRepository : PanacheRepository<NotificationEntity> {

    fun findByDeduplicationKey(key: UUID): Uni<NotificationEntity?> = Panache.withSession {
        find("deduplicationKey", key).firstResult()
    }

    /**
     * Recent accepted PUSH handoffs in one coalescing scope. A null [correlationScope] is the
     * party-wide proposal window; lifecycle notices pass their connection (or party-client) id.
     */
    fun countRecentSentPushes(
        partyId: UUID,
        since: Instant,
        excludeId: UUID,
        templates: Set<String>,
        correlationScope: UUID?,
    ): Uni<Long> = Panache.withSession {
        val query = "partyId = ?1 and status = ?2 and createdAt >= ?3 and notificationId <> ?4 " +
            "and template in (?5) and channel = ?6"
        if (correlationScope == null) {
            count(
                query,
                partyId,
                NotificationOutcome.SENT.name,
                since,
                excludeId,
                templates,
                NotificationChannel.PUSH.name,
            )
        } else {
            count(
                "$query and correlationId = ?7",
                partyId,
                NotificationOutcome.SENT.name,
                since,
                excludeId,
                templates,
                NotificationChannel.PUSH.name,
                correlationScope,
            )
        }
    }

    /** Includes ambiguous provider handoffs; no terminal outcome has been committed for these rows. */
    fun countStalePending(cutoff: Instant): Uni<Long> = Panache.withSession {
        count("status = ?1 and createdAt < ?2", "PENDING", cutoff)
    }

    /**
     * The same population as [countStalePending], split by channel. The total alone cannot say
     * which adapter left a row without an outcome, and answering that used to need a read of the
     * production table.
     */
    fun countStalePendingByChannel(cutoff: Instant): Uni<Map<String, Long>> = Panache.withSession {
        Panache.getSession().chain { session ->
            session.createSelectionQuery(
                "select n.channel, count(n) from NotificationEntity n " +
                    "where n.status = :status and n.createdAt < :cutoff group by n.channel",
                Array<Any>::class.java,
            )
                .setParameter("status", "PENDING")
                .setParameter("cutoff", cutoff)
                .resultList
        }
    }.map { rows: List<Array<Any>> -> rows.associate { row -> row[0] as String to (row[1] as Number).toLong() } }

    suspend fun listAll(page: Int, size: Int): List<NotificationEntity> =
        Panache.withSession { findAll().page(page, size).list() }.awaitSuspending()

    suspend fun countAll(): Long = Panache.withSession { count() }.awaitSuspending()

    suspend fun findByPartyId(partyId: UUID, page: Int, size: Int): List<NotificationEntity> =
        Panache.withSession { find("partyId", partyId).page(page, size).list() }.awaitSuspending()

    // Page + total in a SINGLE reactive session. A request must not chain two separate
    // Panache.withSession calls (list, then count): the second reuses the now-closed session
    // bound to the Vert.x context and throws — which 500'd the notification list endpoint.
    suspend fun pageByParty(partyId: UUID, page: Int, size: Int): Triple<List<NotificationEntity>, Long, Long> =
        Panache.withSession {
            val query = find("partyId = ?1 order by createdAt desc, notificationId desc", partyId)
            query.count().flatMap { total ->
                find("partyId = ?1 and readAt is null", partyId).count().flatMap { unread ->
                    query.page(page, size).list().map { items -> Triple(items, total, unread) }
                }
            }
        }.awaitSuspending()

    /** Keyset paging keeps an arriving row from shifting a later global inbox page. */
    suspend fun pageByPartyBefore(
        partyId: UUID,
        beforeCreatedAt: Instant,
        beforeId: UUID,
        size: Int,
    ): Triple<List<NotificationEntity>, Long, Long> = Panache.withSession {
        val query = find(
            "partyId = ?1 and (createdAt < ?2 or (createdAt = ?2 and notificationId < ?3)) " +
                "order by createdAt desc, notificationId desc",
            partyId,
            beforeCreatedAt,
            beforeId,
        )
        find("partyId", partyId).count().flatMap { total ->
            find("partyId = ?1 and readAt is null", partyId).count().flatMap { unread ->
                query.page(0, size).list().map { items -> Triple(items, total, unread) }
            }
        }
    }.awaitSuspending()

    suspend fun pageAll(page: Int, size: Int): Pair<List<NotificationEntity>, Long> = Panache.withSession {
        val query = findAll()
        query.count().flatMap { total -> query.page(page, size).list().map { items -> items to total } }
    }.awaitSuspending()

    suspend fun findById(id: UUID): NotificationEntity? =
        Panache.withSession { find("notificationId", id).firstResult() }.awaitSuspending()

    /**
     * Party-scoped single read (customer fetch-on-tap, ADR-0135 §3 / issue #1182). The SELECT is
     * scoped by partyId so a customer can only ever read their OWN notification — the same
     * IDOR guard [markRead] applies to the UPDATE. Returns null when the id does not exist OR
     * belongs to a different party (the caller cannot distinguish the two → no existence oracle).
     */
    suspend fun findByIdAndParty(id: UUID, partyId: UUID): NotificationEntity? = Panache.withSession {
        find("notificationId = ?1 and partyId = ?2", id, partyId).firstResult()
    }.awaitSuspending()

    suspend fun deleteByPartyId(partyId: UUID): Long =
        Panache.withTransaction { delete("partyId", partyId) }.awaitSuspending()

    /**
     * Mark one notification read (idempotent). partyId scopes the UPDATE so the edge's
     * injected identity can never mark another party's row (IDOR guard at the data layer).
     * True when the row exists for that party (freshly marked OR already read); false = not found.
     */
    suspend fun markRead(id: UUID, partyId: UUID): Boolean {
        val updated = Panache.withTransaction {
            update(
                "readAt = ?1 where notificationId = ?2 and partyId = ?3 and readAt is null",
                Instant.now(),
                id,
                partyId,
            )
        }.awaitSuspending()
        if (updated > 0) return true
        // 0 rows: either already read (fine, idempotent) or not this party's notification.
        return Panache.withSession {
            find("notificationId = ?1 and partyId = ?2", id, partyId).count()
        }.awaitSuspending() > 0
    }

    /** Mark all of a party's unread notifications read; returns how many flipped. */
    suspend fun markAllRead(partyId: UUID): Int = Panache.withTransaction {
        update("readAt = ?1 where partyId = ?2 and readAt is null", Instant.now(), partyId)
    }.awaitSuspending()

    /**
     * Scoped bulk UPDATE, not find-then-map-then-persist (issue #1393): the terminal status
     * transition inside [OperatorMessageService.compose]'s Mutiny chain used to SELECT the full
     * row (pulling subject/body HTML back out) before UPDATEing it, an extra DB round-trip this
     * file's own [markRead]/[markAllRead] idiom already avoided. `Uni<Void>`, not `suspend`,
     * because the caller composes it directly inside a `mailer.send(...)` reactive chain rather
     * than a coroutine. `sentAt == null` (the FAILED transition) leaves that column untouched.
     */
    fun markTerminalStatus(id: UUID, status: String, sentAt: Instant? = null): Uni<Void> = Panache.withTransaction {
        if (sentAt != null) {
            update("status = ?1, sentAt = ?2 where notificationId = ?3", status, sentAt, id)
        } else {
            update("status = ?1 where notificationId = ?2", status, id)
        }
    }.replaceWithVoid()
}
