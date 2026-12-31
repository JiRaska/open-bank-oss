// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.approval

import com.openbank.libs.approval.ApprovalLimitExceededException
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.arc.properties.IfBuildProperty
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.PanacheRepositoryBase
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.persistence.LockModeType
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Durable domestic-payment maker/checker store. Postgres locks serialize transitions across pods,
 * and the original request binding is retained until the approval expires.
 */
@ApplicationScoped
@IfBuildProperty(name = "openbank.approval.store", stringValue = "postgres", enableIfMissing = false)
class PostgresApprovalStore(
    private val clock: Clock,
    @ConfigProperty(name = MAX_PENDING_CONFIG_KEY, defaultValue = "20")
    private val maxPendingPerMakerAction: Int,
) : ApprovalStore,
    PanacheRepositoryBase<DomesticOperatorApprovalEntity, UUID> {

    override suspend fun create(
        action: String,
        resourceId: String?,
        makerId: String,
        ttlSeconds: Long,
        binding: ApprovalRequestBinding?,
        makerActorKind: MakerActorKind,
    ): PendingApproval = createByPerson(action, resourceId, makerId, null, ttlSeconds, binding, makerActorKind)

    @Suppress("LongParameterList") // ApprovalStore contract with verified person
    override suspend fun createByPerson(
        action: String,
        resourceId: String?,
        makerId: String,
        makerPersonId: String?,
        ttlSeconds: Long,
        binding: ApprovalRequestBinding?,
        makerActorKind: MakerActorKind,
    ): PendingApproval {
        require(ttlSeconds > 0) { "Approval TTL must be positive" }
        require(action.isNotBlank() && makerId.isNotBlank()) { "Approval action and maker are required" }
        return Panache.withTransaction {
            lockMakerAction(action, makerId).flatMap {
                val now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)
                count(
                    "action = ?1 and makerId = ?2 and status = ?3 and expiresAt > ?4",
                    action,
                    makerId,
                    ApprovalStatus.PENDING,
                    now,
                ).flatMap { pending ->
                    if (pending >= maxPendingPerMakerAction) {
                        throw ApprovalLimitExceededException(action, maxPendingPerMakerAction)
                    }
                    val entity = DomesticOperatorApprovalEntity().also {
                        it.id = Ids.newId()
                        it.action = action
                        it.resourceId = resourceId
                        it.makerId = makerId
                        it.makerPersonId = makerPersonId?.trim()?.ifEmpty { null }
                        it.makerActorKind = makerActorKind
                        it.status = ApprovalStatus.PENDING
                        it.createdAt = now
                        it.expiresAt = now.plusSeconds(ttlSeconds)
                        it.requestFingerprint = binding?.fingerprint
                        it.summary = binding?.summary
                    }
                    persistAndFlush(entity).map { entity.toDomain() }
                }
            }
        }.awaitSuspending()
    }

    override suspend fun find(id: String): PendingApproval? {
        val key = parseId(id) ?: return null
        return Panache.withSession {
            findById(key).map { it?.takeIf { row -> row.expiresAt.isAfter(OffsetDateTime.now(clock)) }?.toDomain() }
        }.awaitSuspending()
    }

    override suspend fun findPending(limit: Int): List<PendingApproval> {
        val bounded = limit.coerceIn(1, MAX_PENDING_LIMIT)
        return Panache.withSession {
            find(
                "status = ?1 and expiresAt > ?2 order by createdAt, id",
                ApprovalStatus.PENDING,
                OffsetDateTime.now(clock),
            )
                .range<DomesticOperatorApprovalEntity>(0, bounded - 1).list<DomesticOperatorApprovalEntity>()
                .map { rows -> rows.map { it.toDomain() } }
        }.awaitSuspending()
    }

    override suspend fun decide(id: String, decidedBy: String, approve: Boolean): PendingApproval? =
        decideByPerson(id, decidedBy, null, approve)

    override suspend fun decideByPerson(
        id: String,
        decidedBy: String,
        decidedByPersonId: String?,
        approve: Boolean,
    ): PendingApproval? = transition(id) { entity, now ->
        require(decidedBy.isNotBlank()) { "Checker is required" }
        // Self-approval before status, as the shared contract requires.
        val sameAccount = entity.makerId.trim().equals(decidedBy.trim(), ignoreCase = true)
        val samePerson = entity.makerPersonId?.equals(decidedByPersonId?.trim(), ignoreCase = true) == true
        if (sameAccount || samePerson) throw SelfApprovalNotAllowedException(entity.makerId)
        requireStatus(entity, ApprovalStatus.PENDING)
        entity.status = if (approve) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED
        entity.decidedBy = decidedBy
        entity.decidedAt = now
    }

    override suspend fun markExecuted(id: String): PendingApproval? = transition(id) { entity, now ->
        requireStatus(entity, ApprovalStatus.APPROVED)
        entity.status = ApprovalStatus.EXECUTED
        entity.claimedAt = now
    }

    private suspend fun transition(
        id: String,
        change: (DomesticOperatorApprovalEntity, OffsetDateTime) -> Unit,
    ): PendingApproval? {
        val key = parseId(id) ?: return null
        return Panache.withTransaction {
            findById(key, LockModeType.PESSIMISTIC_WRITE).flatMap { entity ->
                val now = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS)
                if (entity == null || !entity.expiresAt.isAfter(now)) {
                    Uni.createFrom().nullItem<PendingApproval>()
                } else {
                    change(entity, now)
                    flush().map { entity.toDomain() }
                }
            }
        }.awaitSuspending()
    }

    /** Serialises concurrent creates of one maker for one action until the transaction ends. */
    private fun lockMakerAction(action: String, makerId: String): Uni<Any?> = Panache.getSession().flatMap { session ->
        session.createNativeQuery<Any>(
            "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(?1, 0))) AS locked",
        ).setParameter(1, "domestic-approval|$action|$makerId").singleResult
    }

    private fun requireStatus(entity: DomesticOperatorApprovalEntity, expected: ApprovalStatus) {
        if (entity.status != expected) {
            throw InvalidApprovalStateException(entity.id.toString(), expected, entity.status)
        }
    }

    private fun parseId(id: String): UUID? = runCatching { UUID.fromString(id) }.getOrNull()

    companion object {
        const val MAX_PENDING_CONFIG_KEY = "openbank.approval.max-pending-per-maker-action"
        private const val MAX_PENDING_LIMIT = 200
    }
}
