// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.client.JournalEntryView
import com.openbank.transaction.infrastructure.client.JournalLineView
import com.openbank.transaction.infrastructure.client.LedgerCallGuard
import com.openbank.transaction.infrastructure.client.LedgerJournalAdapter
import com.openbank.transaction.infrastructure.client.LedgerRestClient
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import io.temporal.client.WorkflowClient
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0392 delivery check: the record-only path never invokes the ledger posting client.
 *
 * Two halves. Behaviour: the real use case over the real [LedgerJournalAdapter] and a mocked
 * [LedgerRestClient] records successfully, refuses a mismatch and replays, and the client's three
 * write methods are called zero times while its one read is called. Structure: the use case has no
 * constructor dependency through which a posting could even be reached.
 */
class RecordOnlyTransactionNeverPostsTest {

    private val tx = UUID.fromString("9d4f1b20-1111-4abc-8def-0123456789ab")
    private val journal = UUID.fromString("9d4f1b20-2222-4abc-8def-0123456789ab")
    private val pocket = UUID.fromString("9d4f1b20-3333-4abc-8def-0123456789ab")

    private val client = mockk<LedgerRestClient>()
    private val rows = mutableListOf<Transaction>()
    private val service = RecordOnlyTransactionService(
        transactionRepository = Repo(rows),
        ledgerJournals = LedgerJournalAdapter(client),
        eventPublisher = Payloads,
        metrics = MicrometerRecordOnlyMetrics(SimpleMeterRegistry()),
        clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC),
        policy = { false },
    )

    private fun command(amount: String) = RecordOnlyTransactionCommand(
        producer = RecordOnlyProducer.BILLING, transactionId = tx, journalId = journal, accountId = pocket,
        side = PocketSide.DEBIT, amount = BigDecimal(amount), currencyCode = "CZK",
        type = TransactionType.FEE, description = "Monthly fee",
    )

    @Test
    fun `record, mismatch and replay make zero ledger posting calls`(): Unit = runBlocking {
        every { client.getJournal(journal) } returns Uni.createFrom().item(
            JournalEntryView(
                id = journal,
                transactionId = tx,
                status = "POSTED",
                entryDate = "2026-11-30",
                valueDate = "2026-11-30",
                lines = listOf(
                    JournalLineView(pocket, "DEBIT", BigDecimal("49.00"), "CZK"),
                    JournalLineView(null, "CREDIT", BigDecimal("49.00"), "CZK"),
                ),
            ),
        )

        runCatching { service.record(command("50.00")) } // mismatch, refused
        assertThat(service.record(command("49.00")).created).isTrue()
        assertThat(service.record(command("49.00")).created).isFalse() // replay

        verify(atLeast = 1) { client.getJournal(journal) }
        verify(exactly = 0) { client.postJournal(any()) }
        verify(exactly = 0) { client.postSyntheticJournal(any(), any()) }
        verify(exactly = 0) { client.reverseJournal(any(), any()) }
        assertThat(rows).hasSize(1)
    }

    @Test
    fun `the use case has no dependency that can post or start a payment workflow`() {
        val forbidden = setOf(
            LedgerRestClient::class.java,
            LedgerCallGuard::class.java,
            WorkflowClient::class.java,
            jakarta.inject.Provider::class.java,
        )
        RecordOnlyTransactionService::class.java.declaredConstructors.forEach { ctor ->
            ctor.parameterTypes.forEach { type ->
                assertThat(forbidden).describedAs("constructor parameter %s", type).doesNotContain(type)
            }
        }
    }

    private class Repo(private val rows: MutableList<Transaction>) : TransactionRepository {
        override suspend fun findById(id: UUID) = rows.firstOrNull { it.id == id }
        override suspend fun findByIdempotencyKey(key: String) = rows.firstOrNull { it.idempotencyKey == key }
        override suspend fun findByAccountId(accountId: UUID, limit: Int, afterId: UUID?) = rows.toList()
        override suspend fun save(transaction: Transaction, outboxMessage: OutboxMessage) = transaction.also {
            rows +=
                it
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
