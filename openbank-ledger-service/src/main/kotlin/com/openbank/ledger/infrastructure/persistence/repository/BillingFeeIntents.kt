// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.ledger.application.port.out.BillingFeeIntent
import com.openbank.ledger.application.port.out.BillingFeeIntentPort
import com.openbank.ledger.application.usecase.BillingFeePostingService
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalOriginKind
import com.openbank.ledger.domain.model.checkConflict
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.LocalDate
import java.util.UUID

/**
 * The durable claim survives a crash before or after ledger posting. The ledger's existing
 * idempotency registry owns the actual posting; the unique original journal slot owns reversals
 * across partitions and across different caller keys.
 */
@ApplicationScoped
class BillingFeeIntents : BillingFeeIntentPort {
    override suspend fun find(key: String): BillingFeeIntent? = Panache.withSession {
        Panache.getSession().flatMap { session -> find(session, key) }
    }.awaitSuspending()?.toIntent()

    override suspend fun reserve(key: String, request: BillingFeeIntent): BillingFeeIntent = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeMutationQuery(
                "INSERT INTO ledger_billing_fee_intents " +
                    "(idempotency_key, fingerprint, posting_date, pocket_gl_id, income_gl_id, " +
                    "reversal_of_journal_id) " +
                    "VALUES (:key, :hash, :date, :pocket, :income, CAST(:original AS uuid)) " +
                    "ON CONFLICT DO NOTHING",
            ).setParameter("key", key)
                .setParameter("hash", request.fingerprint)
                .setParameter("date", request.postingDate)
                .setParameter("pocket", request.pocketGlId)
                .setParameter("income", request.incomeGlId)
                .setParameter("original", request.originalJournalId)
                .executeUpdate()
                .flatMap { find(session, key) }
        }
    }.awaitSuspending()?.toIntent().let { persisted ->
        checkConflict(persisted != null) { "Fee journal already has a reversal request" }
        checkNotNull(persisted)
    }

    override suspend fun ownsCharge(journalId: UUID): Boolean = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Long>(
                "SELECT count(*) FROM ledger_idempotency j " +
                    "JOIN ledger_billing_fee_intents i ON i.idempotency_key = j.idempotency_key " +
                    "WHERE j.journal_id = :journal AND i.reversal_of_journal_id IS NULL",
            ).setParameter("journal", journalId).singleResult
        }
    }.awaitSuspending() == 1L

    // Two statements on purpose: the row lock first waits for an in-flight journal insert, and only
    // the following statement takes a snapshot that can see the journal that insert committed.
    override suspend fun moveReversal(key: String, from: LocalDate, to: LocalDate): BillingFeeIntent =
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Any>(
                    "SELECT posting_date FROM ledger_billing_fee_intents WHERE idempotency_key = :key FOR UPDATE",
                ).setParameter("key", key).singleResult
                    .flatMap {
                        session.createNativeMutationQuery(
                            "UPDATE ledger_billing_fee_intents SET posting_date = :to " +
                                "WHERE idempotency_key = :key AND posting_date = :from " +
                                "AND reversal_of_journal_id IS NOT NULL " +
                                "AND NOT EXISTS (SELECT 1 FROM ledger_idempotency WHERE idempotency_key = :key)",
                        ).setParameter("to", to)
                            .setParameter("key", key)
                            .setParameter("from", from)
                            .executeUpdate()
                    }
                    .flatMap { find(session, key) }
            }
        }.awaitSuspending().let { checkNotNull(it) { "Billing fee intent disappeared" }.toIntent() }

    private fun find(session: Mutiny.Session, key: String) = session.createNativeQuery<Array<Any?>>(
        "SELECT fingerprint, posting_date, pocket_gl_id, income_gl_id, reversal_of_journal_id " +
            "FROM ledger_billing_fee_intents WHERE idempotency_key = :key",
    ).setParameter("key", key).singleResultOrNull

    private fun Array<Any?>.toIntent(): BillingFeeIntent {
        val columns = iterator()
        return BillingFeeIntent(
            fingerprint = columns.next().toString(),
            postingDate = LocalDate.parse(columns.next().toString()),
            pocketGlId = UUID.fromString(columns.next().toString()),
            incomeGlId = UUID.fromString(columns.next().toString()),
            originalJournalId = columns.next()?.let { UUID.fromString(it.toString()) },
        )
    }
}

/**
 * Binds a dedicated billing fee journal to its intent inside the journal's own transaction. The shared
 * row lock is held to commit, so the intent's date cannot move while its journal is being inserted,
 * and an attempt that read the date before a move is refused before it writes anything.
 */
internal object BillingFeeIntentFence {
    fun check(session: Mutiny.Session, entry: JournalEntry, key: String?): Uni<Void> {
        val dedicated = entry.origin?.let {
            it.kind == JournalOriginKind.BILLING_FEE &&
                it.authenticatedSubmitter == BillingFeePostingService.BILLING_PRINCIPAL
        } == true
        if (!dedicated) return Uni.createFrom().voidItem()
        return session.createNativeQuery<Any>(
            "SELECT posting_date FROM ledger_billing_fee_intents WHERE idempotency_key = :key FOR SHARE",
        ).setParameter("key", key.orEmpty()).singleResultOrNull
            .invoke { reserved ->
                checkConflict(reserved != null && LocalDate.parse(reserved.toString()) == entry.entryDate) {
                    "Billing fee journal does not match the accounting day of its intent"
                }
            }
            .replaceWithVoid()
    }
}
