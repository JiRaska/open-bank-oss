// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.ledger.application.port.`in`.RestrictionProjection
import com.openbank.ledger.application.port.out.RestrictionProjectionRepository
import com.openbank.ledger.domain.model.LedgerConflictException
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RevisionGuard
import com.openbank.libs.restriction.RevisionOutcome
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

@ApplicationScoped
class PanacheRestrictionProjectionRepository(
    private val outboxRepository: LedgerOutboxRepositoryImpl,
    private val clock: Clock,
) : RestrictionProjectionRepository {

    override suspend fun project(
        restriction: Restriction,
        accountId: UUID,
        outbox: (accountRevision: Long) -> OutboxMessage,
    ): RestrictionProjection = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            // Restriction id first, then account: two first deliveries of one id naming different
            // accounts serialise here instead of racing to a primary-key violation.
            RestrictionRows.lockRestriction(session, restriction.restrictionId)
                .flatMap { RestrictionRows.lock(session, accountId) }
                .flatMap { RestrictionRows.byId(session, restriction.restrictionId) }
                .flatMap { current ->
                    when (val outcome = RevisionGuard.evaluate(current, restriction)) {
                        RevisionOutcome.CONFLICT -> Uni.createFrom().failure(
                            LedgerConflictException(
                                "Restriction ${restriction.restrictionId} conflicts with its stored snapshot",
                            ),
                        )
                        RevisionOutcome.APPLY -> store(session, restriction, accountId, current != null, outbox)
                            .map { RestrictionProjection(outcome, it) }
                        RevisionOutcome.DUPLICATE, RevisionOutcome.STALE ->
                            RestrictionRows.accountRevision(session, accountId)
                                .map { RestrictionProjection(outcome, checkNotNull(it)) }
                    }
                }
        }
    }.awaitSuspending()

    private fun store(
        session: Mutiny.Session,
        r: Restriction,
        accountId: UUID,
        exists: Boolean,
        outbox: (Long) -> OutboxMessage,
    ): Uni<Long> {
        val now = OffsetDateTime.now(clock)
        val bump = session.createNativeQuery<Any>(
            """
            INSERT INTO ledger_restriction_account (account_id, revision, updated_at) VALUES (:a, 1, :now)
            ON CONFLICT (account_id) DO UPDATE SET revision = ledger_restriction_account.revision + 1,
                updated_at = EXCLUDED.updated_at
            RETURNING revision
            """.trimIndent(),
        ).setParameter("a", accountId).setParameter("now", now).singleResult.map { (it as Number).toLong() }
        val currency = (r.identity.scope as? RestrictionScope.Pocket)?.currency?.code
        val write = if (exists) UPDATE else INSERT
        return bump.flatMap { revision ->
            session.createNativeQuery<Any>(write)
                .setParameter("id", r.restrictionId)
                .setParameter("a", accountId)
                .setParameter("ccy", currency)
                .setParameter("source", r.identity.source.name)
                .setParameter("kind", r.identity.legalKind?.name)
                .setParameter("rep", r.representationRef?.toString())
                .setParameter("rev", r.revision)
                .setParameter("disp", r.disposition.name)
                .setParameter("full", r.amount == RestrictionAmount.Full)
                .setParameter("limited", (r.amount as? RestrictionAmount.Limited)?.value)
                .setParameter("protected", r.protectedAmount?.value)
                .setParameter("tip", r.tippingOff.name)
                .setParameter("sha", r.contentSha256)
                .setParameter("now", now)
                .executeUpdate()
                .invoke { rows ->
                    // The guard proved identity; a write that matches nothing must not report APPLY.
                    check(rows == 1) { "Restriction ${r.restrictionId} snapshot write matched $rows rows" }
                }
                .flatMap { outboxRepository.persistInTransaction(outbox(revision)) }
                .replaceWith(revision)
        }
    }

    private companion object {
        val INSERT = """
            INSERT INTO ledger_restriction (restriction_id, account_id, currency, source, legal_kind,
                representation_ref, revision, disposition, full_hold, limited_amount, protected_amount,
                tipping_off, content_sha256, applied_at)
            VALUES (:id, :a, CAST(:ccy AS char(3)), :source, CAST(:kind AS varchar), CAST(CAST(:rep AS text) AS uuid),
                :rev, :disp, :full, CAST(:limited AS numeric), CAST(:protected AS numeric), :tip, :sha, :now)
        """.trimIndent()

        // Identity columns (account, currency, source, legal kind) are deliberately NOT updated: the
        // revision guard has already proven them equal.
        val UPDATE = """
            UPDATE ledger_restriction SET revision = :rev, disposition = :disp, full_hold = :full,
                limited_amount = CAST(:limited AS numeric), protected_amount = CAST(:protected AS numeric),
                representation_ref = CAST(CAST(:rep AS text) AS uuid), tipping_off = :tip, content_sha256 = :sha,
                applied_at = :now
            WHERE restriction_id = :id AND account_id = :a
              AND currency IS NOT DISTINCT FROM CAST(:ccy AS char(3)) AND source = :source
              AND legal_kind IS NOT DISTINCT FROM CAST(:kind AS varchar)
        """.trimIndent()
    }
}
