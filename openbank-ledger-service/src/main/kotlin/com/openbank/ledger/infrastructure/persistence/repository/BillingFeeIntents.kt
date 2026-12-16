// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.ledger.application.port.out.BillingFeeIntent
import com.openbank.ledger.application.port.out.BillingFeeIntentPort
import com.openbank.ledger.domain.model.checkConflict
import io.quarkus.hibernate.reactive.panache.Panache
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
