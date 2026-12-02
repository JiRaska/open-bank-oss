// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.DelegationOutboxRepository
import com.openbank.delegation.application.port.out.McpSpendingMandateConflictException
import com.openbank.delegation.application.port.out.McpSpendingMandateRepository
import com.openbank.delegation.domain.event.McpSpendingMandateChanged
import com.openbank.delegation.domain.model.McpSpendingMandate
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/**
 * ADR-0400 D1/D8 — the only writer of `mcp_spending_mandates`. Every write takes the grant row
 * `FOR UPDATE` (the same lock approval takes), compares the expected revision, and commits the
 * mandate rows with their outbox event in one transaction.
 */
@ApplicationScoped
class McpSpendingMandateStore(
    private val outbox: DelegationOutboxRepository,
    private val objectMapper: ObjectMapper,
) : McpSpendingMandateRepository {
    override suspend fun find(grantId: UUID): McpSpendingMandate? = Panache.withSession {
        Panache.getSession().flatMap { McpMandateEnforcer.load(it, grantId) }
    }.awaitSuspending()

    /**
     * Replace (or, with [next] == null, remove) the grant's mandate if its current revision is
     * still [expectedRevision] (null = "there is none"). Returns the stored mandate.
     */
    override suspend fun write(
        expectedRevision: Long?,
        grantId: UUID,
        next: McpSpendingMandate?,
        event: (McpSpendingMandate?) -> McpSpendingMandateChanged,
    ): McpSpendingMandate? = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<String>(McpMandateEnforcer.LOCK_GRANT_FOR_APPROVAL_SQL)
                .setParameter("grant", grantId)
                .resultList
                .flatMap { McpMandateEnforcer.load(session, grantId) }
                .flatMap { current ->
                    if (current?.revision != expectedRevision) {
                        return@flatMap Uni.createFrom().failure<McpSpendingMandate?>(
                            McpSpendingMandateConflictException(),
                        )
                    }
                    val stored = next?.copy(
                        id = current?.id ?: next.id,
                        revision = current?.let { Math.addExact(it.revision, 1) } ?: 0,
                    )
                    delete(session, grantId)
                        .flatMap { if (stored == null) Uni.createFrom().voidItem() else insert(session, stored) }
                        .flatMap {
                            val changed = event(stored)
                            outbox.persistInTransaction(
                                OutboxMessage(
                                    aggregateId = changed.aggregateId,
                                    eventType = changed.eventType,
                                    payload = objectMapper.writeValueAsString(changed),
                                    createdAt = changed.occurredAt,
                                ),
                            )
                        }
                        .replaceWith(stored)
                }
        }
    }.awaitSuspending()

    private fun delete(session: Mutiny.Session, grantId: UUID): Uni<Void> =
        session.createNativeQuery<Any>("delete from mcp_spending_mandates where grant_id = :grant")
            .setParameter("grant", grantId)
            .executeUpdate()
            .replaceWithVoid()

    private fun insert(session: Mutiny.Session, m: McpSpendingMandate): Uni<Void> {
        var chain: Uni<Void> = session.createNativeQuery<Any>(INSERT_SQL)
            .setParameter("id", m.id)
            .setParameter("grant", m.grantId)
            .setParameter("currency", m.currency)
            .setParameter("perPayment", m.maxPerPayment)
            .setParameter("perPeriod", m.maxPerPeriod)
            .setParameter("periodSeconds", m.period?.seconds)
            .setParameter("policy", m.payeePolicy.name)
            .setParameter("expiresAt", m.expiresAt)
            .setParameter("revision", m.revision)
            .executeUpdate()
            .replaceWithVoid()
        m.listedPayeeIbans.forEach { iban ->
            chain = chain.flatMap {
                session.createNativeQuery<Any>(INSERT_PAYEE_SQL)
                    .setParameter("mandate", m.id)
                    .setParameter("iban", iban)
                    .executeUpdate()
                    .replaceWithVoid()
            }
        }
        return chain
    }

    private companion object {
        const val INSERT_SQL = """
            insert into mcp_spending_mandates (id, grant_id, currency, max_per_payment, max_per_period,
                period_seconds, payee_policy, expires_at, revision, updated_at)
            values (:id, :grant, :currency, cast(:perPayment as numeric), cast(:perPeriod as numeric),
                cast(:periodSeconds as bigint), :policy, cast(:expiresAt as timestamptz), :revision,
                statement_timestamp())
        """
        const val INSERT_PAYEE_SQL =
            "insert into mcp_spending_mandate_payees (mandate_id, iban) values (:mandate, :iban)"
    }
}
