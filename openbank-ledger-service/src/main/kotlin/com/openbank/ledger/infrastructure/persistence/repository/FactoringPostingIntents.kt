// SPDX-License-Identifier: Apache-2.0
package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.ledger.application.port.out.FactoringPostingIntent
import com.openbank.ledger.application.port.out.FactoringPostingIntentPort
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.checkConflict
import com.openbank.ledger.domain.model.requireValid
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.LocalDate
import java.util.UUID

@ApplicationScoped
class FactoringPostingIntents : FactoringPostingIntentPort {
    override suspend fun reserve(intent: FactoringPostingIntent, newLineCount: Int?): FactoringPostingIntent =
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                validateLineCount(session, newLineCount).flatMap {
                    session.createNativeMutationQuery(
                        "INSERT INTO ledger_factoring_posting_intents " +
                            "(idempotency_key, transaction_id, fingerprint, posting_date) " +
                            "VALUES (:key, :tx, :hash, :date) " +
                            "ON CONFLICT DO NOTHING",
                    ).setParameter("key", intent.key)
                        .setParameter("tx", intent.transactionId)
                        .setParameter("hash", intent.fingerprint)
                        .setParameter("date", intent.postingDate)
                        .executeUpdate().flatMap { read(session, intent.key, lock = false) }
                }
            }
        }.awaitSuspending().let {
            checkConflict(it == intent) { "Factoring posting identity is reserved for different facts" }
            checkNotNull(it)
        }

    private fun validateLineCount(session: Mutiny.Session, newLineCount: Int?): Uni<Void> {
        if (newLineCount == null) return Uni.createFrom().voidItem()
        return session.createNativeQuery<Int>("SELECT ledger_max_journal_lines()").singleResult
            .invoke { maxLines ->
                requireValid(newLineCount <= maxLines) { "Factoring journal exceeds the ledger line limit" }
            }
            .replaceWithVoid()
    }

    companion object {
        internal fun read(session: Mutiny.Session, key: String, lock: Boolean): Uni<FactoringPostingIntent?> =
            session.createNativeQuery<Array<Any>>(
                "SELECT transaction_id, fingerprint, posting_date FROM ledger_factoring_posting_intents " +
                    "WHERE idempotency_key = :key" + if (lock) " FOR SHARE" else "",
            ).setParameter("key", key).singleResultOrNull.map { row ->
                row?.let {
                    FactoringPostingIntent(
                        key,
                        UUID.fromString(it[0].toString()),
                        it[1].toString(),
                        LocalDate.parse(it[2].toString()),
                    )
                }
            }
    }
}

/** Holds the intent lock in the journal's own transaction, before journal/outbox persistence. */
internal object FactoringPostingIntentFence {
    fun check(session: Mutiny.Session, entry: JournalEntry, key: String?): Uni<Void> {
        if (!entry.factoringPosting) return Uni.createFrom().voidItem()
        checkConflict(key != null) { "Factoring journal must use a reserved intent key" }
        val intentKey = checkNotNull(key)
        val expected = FactoringPostingIntent.from(intentKey, entry)
        return FactoringPostingIntents.read(session, intentKey, lock = true).invoke { intent ->
            checkConflict(intent == expected) { "Factoring journal does not match its reserved posting intent" }
        }.replaceWithVoid()
    }
}
