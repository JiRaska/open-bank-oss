// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.DelegationConcurrentTransitionException
import com.openbank.delegation.application.port.out.DelegationExpiryWatch
import com.openbank.delegation.application.port.out.DelegationOutboxRepository
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.GrantValidityRepository
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.infrastructure.persistence.entity.DelegationGrantEntity
import com.openbank.libs.domain.event.DomainEvent
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.OffsetDateTime
import java.util.UUID

@ApplicationScoped
@Suppress("TooManyFunctions") // One aggregate adapter keeps lifecycle writes and reads transactionally coherent.
class DelegationRepositoryImpl(
    private val outboxRepository: DelegationOutboxRepository,
    private val objectMapper: ObjectMapper,
) : DelegationRepository,
    DelegationExpiryWatch,
    GrantValidityRepository,
    PanacheRepository<DelegationGrantEntity> {

    override suspend fun save(grant: DelegationGrant, event: DomainEvent): DelegationGrant = Panache.withTransaction {
        saveInTransaction(grant, event)
    }.awaitSuspending()

    internal fun saveInTransaction(grant: DelegationGrant, event: DomainEvent): Uni<DelegationGrant> {
        val write = if (
            grant.status == DelegationStatus.OFFERED && grant.lifecycleRevision == INITIAL_LIFECYCLE_REVISION
        ) {
            persistNew(grant)
        } else {
            updateLifecycle(grant).replaceWith(grant)
        }
        return write.flatMap { saved ->
            outboxRepository.persistInTransaction(outboxMessage(event)).replaceWith(saved)
        }.flatMap { saved -> closeProposalsIfInactive(saved).replaceWith(saved) }
    }

    /**
     * ADR-0383 D6: a grant that leaves ACTIVE takes its PENDING payment proposals with it, in the
     * SAME transaction, so a revoked or suspended MCP_CLIENT grant leaves nothing approvable.
     */
    @Inject
    lateinit var paymentProposals: PaymentProposalRepository

    private fun closeProposalsIfInactive(grant: DelegationGrant): Uni<Void> =
        if (grant.granteeType == DelegationGranteeType.MCP_CLIENT && grant.status != DelegationStatus.ACTIVE) {
            paymentProposals.rejectPendingForGrants(listOf(grant.id), OffsetDateTime.now())
        } else {
            Uni.createFrom().voidItem()
        }

    private fun persistNew(grant: DelegationGrant): Uni<DelegationGrant> = Panache.getSession().flatMap { session ->
        session.persist(DelegationGrantEntity.fromDomain(grant)).replaceWith(grant)
    }

    /**
     * Compare-and-set only the lifecycle-owned mutable fields. Capabilities, parties and resource
     * are immutable after offer, so there is no reason to merge a detached full row. The V8 trigger
     * independently enforces the state graph and revision increment, including for an older writer
     * that is still rolling out and does not know this column.
     */
    override suspend fun shortenValidity(
        grant: DelegationGrant,
        previousValidTo: java.time.OffsetDateTime?,
        event: DomainEvent,
    ): Boolean = Panache.withTransaction {
        // The V54 trigger on valid_to clamps the grant's spending mandate in this same transaction.
        val written = if (previousValidTo == null) {
            update(
                "validTo = ?1, updatedAt = ?2 where id = ?3 and status = 'ACTIVE' and validTo is null",
                grant.validTo,
                grant.updatedAt,
                grant.id,
            )
        } else {
            update(
                "validTo = ?1, updatedAt = ?2 where id = ?3 and status = 'ACTIVE' and validTo = ?4",
                grant.validTo,
                grant.updatedAt,
                grant.id,
                previousValidTo,
            )
        }
        written
            .flatMap { count ->
                if (count != 1) {
                    Uni.createFrom().item(false)
                } else {
                    outboxRepository.persistInTransaction(outboxMessage(event)).replaceWith(true)
                }
            }
    }.awaitSuspending()

    private fun updateLifecycle(grant: DelegationGrant): Uni<Int> {
        val expectedRevision = grant.lifecycleRevision - 1
        if (expectedRevision < INITIAL_LIFECYCLE_REVISION) {
            return Uni.createFrom().failure(
                IllegalArgumentException("lifecycle transition must advance revision from zero"),
            )
        }
        return update(
            "status = ?1, lifecycleRevision = ?2, acceptScaSessionId = ?3, updatedAt = ?4, " +
                "closedAt = ?5, closedBy = ?6, closedReason = ?7, " +
                "granteeStatutoryOperationId = ?8 where id = ?9 and lifecycleRevision = ?10",
            grant.status,
            grant.lifecycleRevision,
            grant.acceptScaSessionId,
            grant.updatedAt,
            grant.closedAt,
            grant.closedBy,
            grant.closedReason,
            grant.granteeStatutoryOperationId,
            grant.id,
            expectedRevision,
        ).flatMap { count ->
            if (count == 1) {
                Uni.createFrom().item(count)
            } else {
                Uni.createFrom().failure(
                    DelegationConcurrentTransitionException(grant.id, expectedRevision),
                )
            }
        }
    }

    private fun outboxMessage(event: DomainEvent): OutboxMessage = OutboxMessage(
        aggregateId = event.aggregateId,
        eventType = event.eventType,
        payload = objectMapper.writeValueAsString(event),
        createdAt = event.occurredAt,
    )

    override suspend fun findById(id: UUID): DelegationGrant? =
        Panache.withSession { find("id", id).firstResult<DelegationGrantEntity>() }.awaitSuspending()?.toDomain()

    override suspend fun findByGrantorId(grantorPartyId: UUID): List<DelegationGrant> =
        Panache.withSession { find("grantorPartyId", grantorPartyId).list<DelegationGrantEntity>() }
            .awaitSuspending().map { it.toDomain() }

    override suspend fun findByGranteeId(granteePartyId: UUID): List<DelegationGrant> =
        Panache.withSession { find("granteePartyId", granteePartyId).list<DelegationGrantEntity>() }
            .awaitSuspending().map { it.toDomain() }

    override suspend fun findActiveByGranteeAndResource(
        granteePartyId: UUID,
        resourceType: DelegationResourceType,
        resourceId: UUID,
    ): List<DelegationGrant> = Panache.withSession {
        // PARTY grantees only. `delegation.check` is keyed by grantee, and every customer of one MCP
        // client shares that client's derived grantee id (ADR-0383 Context 1), so it can never answer
        // an MCP question correctly; and it would bypass the per-client kill switch (ADR-0384 D4),
        // which only the (party, client, key) resolver enforces. MCP access is resolved there alone.
        find(
            "granteePartyId = ?1 and resourceType = ?2 and resourceId = ?3 and status = 'ACTIVE' and granteeType = ?4",
            granteePartyId,
            resourceType,
            resourceId,
            DelegationGranteeType.PARTY,
        ).list<DelegationGrantEntity>()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun findActiveMcpClientGrants(
        grantorPartyId: UUID,
        clientId: String,
        keyThumbprint: String,
    ): List<DelegationGrant> = Panache.withSession {
        find(
            "grantorPartyId = ?1 and granteeClientId = ?2 and granteeKeyThumbprint = ?3 " +
                "and granteeType = ?4 and status = 'ACTIVE'",
            grantorPartyId,
            clientId,
            keyThumbprint,
            DelegationGranteeType.MCP_CLIENT,
        ).list<DelegationGrantEntity>()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun findActiveHostedMcpClientGrants(
        grantorPartyId: UUID,
        clientId: String,
        connectionId: UUID,
    ): List<DelegationGrant> = Panache.withSession {
        find(
            "grantorPartyId = ?1 and granteeClientId = ?2 and mcpConnectionId = ?3 " +
                "and granteeType = ?4 and granteeKeyThumbprint is null and status = 'ACTIVE'",
            grantorPartyId,
            clientId,
            connectionId,
            DelegationGranteeType.MCP_CLIENT,
        ).list<DelegationGrantEntity>()
    }.awaitSuspending().map { it.toDomain() }

    override suspend fun findActiveWithRecertificationAudience(): List<DelegationGrant> {
        val entities = Panache.withSession {
            find(
                "status = 'ACTIVE' and recertificationAudience is not null",
            ).list<DelegationGrantEntity>()
        }.awaitSuspending()
        return entities.map { it.toDomain() }
    }

    override fun findExpiredActive(threshold: OffsetDateTime): Uni<List<DelegationGrant>> = Panache.withSession {
        find("status = 'ACTIVE' and validTo is not null and validTo < ?1", threshold)
            .list<DelegationGrantEntity>()
    }.map { list -> list.map { it.toDomain() } }

    override fun markExpired(
        id: UUID,
        expectedLifecycleRevision: Long,
        expiredAt: OffsetDateTime,
        event: DomainEvent?,
    ): Uni<Boolean> = Panache.withTransaction {
        update(
            "status = 'EXPIRED', lifecycleRevision = lifecycleRevision + 1, " +
                "updatedAt = ?1, closedAt = ?1 where id = ?2 and status = 'ACTIVE' " +
                "and lifecycleRevision = ?3",
            expiredAt,
            id,
            expectedLifecycleRevision,
        ).flatMap { count ->
            if (count > 0) {
                val enqueued = event?.let { outboxRepository.persistInTransaction(outboxMessage(it)) }
                    ?: Uni.createFrom().voidItem()
                enqueued
                    .flatMap { paymentProposals.rejectPendingForGrants(listOf(id), expiredAt) }
                    .replaceWith(true)
            } else {
                Uni.createFrom().item(false)
            }
        }
    }

    override fun countOverdueActivePartyGrants(before: OffsetDateTime): Uni<Long> = Panache.withSession {
        count(
            "status = 'ACTIVE' and granteeType = ?1 and validTo is not null and validTo < ?2",
            DelegationGranteeType.PARTY,
            before,
        )
    }

    private companion object {
        const val INITIAL_LIFECYCLE_REVISION = 0L
    }
}
