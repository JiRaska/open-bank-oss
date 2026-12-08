// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.out.LedgerJournalLineView
import com.openbank.transaction.application.port.out.LedgerJournalPort
import com.openbank.transaction.application.port.out.LedgerJournalView
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.persistence.PersistenceException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * The loser of a concurrent insert. Both candidates passed the replay lookup before either
 * committed; the winner's row lands, the loser's INSERT dies on a unique claim. Postgres fires the
 * BEFORE INSERT triggers in name order, so an identical same-producer retry trips the V26 id claim
 * (`pk_record_only_transaction_ids`) FIRST, not the idempotency key claim. Review finding on
 * #17851: that path used to answer a valid retry with a terminal 409 fact_mismatch (dead-lettered).
 */
class RecordOnlyTransactionConcurrentRaceTest {

    private val txId = UUID.fromString("c0ffee00-1111-4abc-8def-0123456789ab")
    private val pocket = UUID.fromString("c0ffee00-3333-4abc-8def-0123456789ab")
    private val day = LocalDate.of(2026, 11, 30)

    private fun command(producer: RecordOnlyProducer, type: TransactionType) = RecordOnlyTransactionCommand(
        producer = producer, transactionId = txId, journalId = txId, accountId = pocket,
        side = PocketSide.CREDIT, amount = BigDecimal("3.00"), currencyCode = "CZK",
        type = type, description = "posting",
    )

    private fun service(repo: TransactionRepository, lineAmount: String = "3.00") = RecordOnlyTransactionService(
        transactionRepository = repo,
        ledgerJournals = object : LedgerJournalPort {
            override suspend fun findJournal(journalId: UUID) = LedgerJournalView(
                id = journalId,
                transactionId = txId,
                status = "POSTED",
                entryDate = day,
                valueDate = day,
                lines = listOf(LedgerJournalLineView(pocket, "CREDIT", BigDecimal(lineAmount), "CZK")),
            )
        },
        eventPublisher = Payloads,
        metrics = MicrometerRecordOnlyMetrics(SimpleMeterRegistry()),
        clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC),
        policy = { false },
    )

    @ParameterizedTest(name = "losing on {0}")
    @ValueSource(strings = ["pk_record_only_transaction_ids", "pk_transaction_idempotency_keys"])
    fun `an identical same-producer retry that loses the race is an idempotent replay`(constraint: String) {
        val winner = runBlocking {
            service(
                RacingRepo(null, constraint),
            ).record(command(RecordOnlyProducer.INTEREST, TransactionType.INTEREST))
        }.transaction
        val repo = RacingRepo(winner, constraint)

        val result = runBlocking {
            service(
                repo,
            ).record(command(RecordOnlyProducer.INTEREST, TransactionType.INTEREST))
        }

        assertThat(result.created).isFalse()
        assertThat(result.transaction).isEqualTo(winner)
        assertThat(repo.rows).containsExactly(winner)
    }

    @ParameterizedTest(name = "losing on {0}")
    @ValueSource(strings = ["pk_record_only_transaction_ids", "pk_transaction_idempotency_keys"])
    fun `a same-producer race carrying DIFFERENT facts is fact_mismatch, never a replay`(constraint: String) {
        val winner = runBlocking {
            service(RacingRepo(null, constraint)).record(command(RecordOnlyProducer.INTEREST, TransactionType.INTEREST))
        }.transaction
        val repo = RacingRepo(winner, constraint)
        val differentAmount = command(
            RecordOnlyProducer.INTEREST,
            TransactionType.INTEREST,
        ).copy(amount = BigDecimal("4.00"))

        val refusal = runCatching {
            runBlocking { service(repo, lineAmount = "4.00").record(differentAmount) }
        }.exceptionOrNull()

        // The ledger still matches the loser (its journal line is 4.00) so only the race recovery decides.
        assertThat((refusal as RecordOnlyRejectedException).reason).isEqualTo(RecordOnlyFailureReason.FACT_MISMATCH)
        assertThat(repo.rows).containsExactly(winner)
    }

    @ParameterizedTest(name = "losing on {0}")
    @ValueSource(strings = ["pk_record_only_transaction_ids"])
    fun `another producer that loses the race on the id claim is producer_conflict`(constraint: String) {
        val winner = runBlocking {
            service(
                RacingRepo(null, constraint),
            ).record(command(RecordOnlyProducer.INTEREST, TransactionType.INTEREST))
        }.transaction
        val repo = RacingRepo(winner, constraint)

        val refusal = runCatching {
            runBlocking {
                service(repo).record(command(RecordOnlyProducer.BILLING, TransactionType.FEE))
            }
        }.exceptionOrNull()

        assertThat((refusal as RecordOnlyRejectedException).reason).isEqualTo(RecordOnlyFailureReason.PRODUCER_CONFLICT)
        assertThat(repo.rows).containsExactly(winner)
    }

    /**
     * Before save the winner is invisible (both lookups miss, as for two uncommitted contenders);
     * save then fails on [constraint] and the winner becomes visible, exactly what the loser sees
     * once the winner commits. With no [winner] it is an ordinary first write.
     */
    private class RacingRepo(private val winner: Transaction?, private val constraint: String) :
        RecordOnlyTestRepository {
        val rows = mutableListOf<Transaction>()
        override suspend fun findById(id: UUID) = rows.firstOrNull { it.id == id }
        override suspend fun findByIdempotencyKey(key: String) = rows.firstOrNull { it.idempotencyKey == key }
        override suspend fun findByAccountId(accountId: UUID, limit: Int, afterId: UUID?) = rows.toList()
        override suspend fun save(transaction: Transaction, outboxMessage: OutboxMessage): Transaction {
            if (winner == null) return transaction.also { rows += it }
            rows += winner
            throw PersistenceException(
                "flush failed",
                SQLException("duplicate key value violates unique constraint \"$constraint\"", "23505"),
            )
        }
        override suspend fun update(transaction: Transaction) = error("record-only never updates")
        override suspend fun update(transaction: Transaction, outboxMessage: OutboxMessage) = error("never")
        override suspend fun countStuckSagas(olderThan: Instant) = 0L
    }

    private object Payloads : TransactionEventPublisher {
        override fun initiatedPayload(transaction: Transaction) = error("record-only never emits initiated")
        override fun completedPayload(transaction: Transaction) = "{}"
        override fun failedPayload(transaction: Transaction, reason: String) = error("unexpected")
        override fun reversedPayload(transaction: Transaction, reason: String) = error("unexpected")
        override fun settledPayload(transaction: Transaction, journalId: UUID) = error("unexpected")
    }
}
