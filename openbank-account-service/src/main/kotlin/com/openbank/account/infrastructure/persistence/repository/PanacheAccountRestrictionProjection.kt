// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.application.usecase.AccountRestrictionConflictException
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.account.infrastructure.persistence.entity.AccountRestrictionEntity
import com.openbank.account.infrastructure.persistence.entity.AccountRestrictionWatermarkEntity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RevisionGuard
import com.openbank.libs.restriction.RevisionOutcome
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Instant
import java.util.UUID

@ApplicationScoped
class PanacheAccountRestrictionProjection : AccountRestrictionProjection {

    override suspend fun project(incoming: AccountRestriction): RevisionOutcome = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            lock(session, incoming.restriction.restrictionId)
                .flatMap { session.find(AccountRestrictionEntity::class.java, incoming.restriction.restrictionId) }
                .flatMap { current ->
                    when (
                        val outcome = RevisionGuard.evaluate(
                            current?.toDomain()?.restriction,
                            incoming.restriction,
                        )
                    ) {
                        RevisionOutcome.CONFLICT -> Uni.createFrom().failure(
                            AccountRestrictionConflictException(
                                "Restriction ${incoming.restriction.restrictionId} conflicts with its stored snapshot",
                            ),
                        )
                        RevisionOutcome.APPLY -> session.merge(AccountRestrictionEntity.from(incoming))
                            .flatMap { advanceWatermark(session, incoming.watermark, incoming.projectedAt) }
                            .replaceWith(outcome)
                        RevisionOutcome.DUPLICATE, RevisionOutcome.STALE ->
                            advanceWatermark(session, incoming.watermark, incoming.projectedAt).replaceWith(outcome)
                    }
                }
        }
    }.awaitSuspending()

    override suspend fun findById(restrictionId: UUID): AccountRestriction? = Panache.withSession {
        Panache.getSession().flatMap { session -> session.find(AccountRestrictionEntity::class.java, restrictionId) }
    }.awaitSuspending()?.toDomain()

    override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> =
        Panache.withSession {
            Panache.getSession().flatMap { session ->
                session.createQuery(
                    "FROM AccountRestrictionEntity WHERE " +
                        "(scopeType = 'ACCOUNT' and scopeId = :accountId) or " +
                        "(scopeType = 'POCKET' and scopeId = :accountId) or (scopeType = 'PARTY' and scopeId = :partyId)",
                    AccountRestrictionEntity::class.java,
                ).setParameter("accountId", accountId).setParameter("partyId", partyId).resultList
            }
        }.awaitSuspending().map(AccountRestrictionEntity::toDomain)

    override suspend fun findForAccounts(accounts: List<Pair<UUID, UUID>>): Map<UUID, List<AccountRestriction>> {
        if (accounts.isEmpty()) return emptyMap()
        val accountIds = accounts.mapTo(linkedSetOf()) { it.first }
        val partyIds = accounts.mapTo(linkedSetOf()) { it.second }
        val projected = Panache.withSession {
            Panache.getSession().flatMap { session ->
                session.createQuery(
                    "FROM AccountRestrictionEntity WHERE " +
                        "((scopeType = 'ACCOUNT' or scopeType = 'POCKET') and scopeId in :accountIds) or " +
                        "(scopeType = 'PARTY' and scopeId in :partyIds)",
                    AccountRestrictionEntity::class.java,
                ).setParameter("accountIds", accountIds).setParameter("partyIds", partyIds).resultList
            }
        }.awaitSuspending().map(AccountRestrictionEntity::toDomain)
        val grouped = accounts.associate { it.first to mutableListOf<AccountRestriction>() }
        projected.forEach { restriction ->
            when (val scope = restriction.restriction.identity.scope) {
                is RestrictionScope.Account -> grouped[scope.accountId]?.add(restriction)
                is RestrictionScope.Pocket -> grouped[scope.accountId]?.add(restriction)
                is RestrictionScope.Party -> accounts.forEach { (accountId, partyId) ->
                    if (partyId == scope.partyId) grouped.getValue(accountId).add(restriction)
                }
            }
        }
        return grouped
    }

    override suspend fun watermark(): AccountRestrictionWatermark? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.find(AccountRestrictionWatermarkEntity::class.java, true)
        }
    }.awaitSuspending()?.toDomain()

    private fun lock(session: Mutiny.Session, restrictionId: UUID): Uni<Void> = session.createNativeQuery<Any>(
        "SELECT CAST(pg_advisory_xact_lock(hashtextextended('account-restriction:' || CAST(:id AS text), 397)) AS text)",
    ).setParameter("id", restrictionId.toString()).singleResult.replaceWithVoid()

    private fun advanceWatermark(session: Mutiny.Session, watermark: Instant, observedAt: Instant): Uni<Void> =
        session.createNativeQuery<Any>(
            """
            INSERT INTO account_restriction_watermark (id, watermark, observed_at)
            VALUES (TRUE, :watermark, :observedAt)
            ON CONFLICT (id) DO UPDATE SET
                observed_at = CASE
                    WHEN EXCLUDED.watermark > account_restriction_watermark.watermark THEN EXCLUDED.observed_at
                    ELSE account_restriction_watermark.observed_at
                END,
                watermark = GREATEST(account_restriction_watermark.watermark, EXCLUDED.watermark)
            """.trimIndent(),
        ).setParameter("watermark", watermark).setParameter("observedAt", observedAt).executeUpdate().replaceWithVoid()
}
