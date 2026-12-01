// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.out.LedgerJournalLineView
import com.openbank.transaction.application.port.out.LedgerJournalPort
import com.openbank.transaction.application.port.out.LedgerJournalView
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0392 delivery check step 5: a transactionId recorded by producer A and replayed by producer B
 * answers 409, leaves the stored row unchanged, and adds exactly one
 * `openbank_record_only_failures_total{reason="producer_conflict"}` (wired through the real
 * Micrometer adapter and the shared DomainExceptionMapper, not a fake).
 */
class RecordOnlyTransactionProducerConflictTest {

    private val txId = UUID.fromString("5b0e7d1c-1111-4abc-8def-0123456789ab")
    private val journalId = UUID.fromString("5b0e7d1c-2222-4abc-8def-0123456789ab")
    private val pocket = UUID.fromString("5b0e7d1c-3333-4abc-8def-0123456789ab")
    private val day = LocalDate.of(2026, 11, 30)

    private val rows = mutableListOf<Transaction>()
    private val registry = SimpleMeterRegistry()
    private val service = RecordOnlyTransactionService(
        transactionRepository = InMemoryRepo(rows),
        ledgerJournals = object : LedgerJournalPort {
            override suspend fun findJournal(journalId: UUID) = LedgerJournalView(
                id = journalId,
                transactionId = txId,
                status = "POSTED",
                entryDate = day,
                valueDate = day,
                lines = listOf(LedgerJournalLineView(pocket, "CREDIT", BigDecimal("5.00"), "CZK")),
            )
        },
        eventPublisher = Payloads,
        metrics = MicrometerRecordOnlyMetrics(registry),
        clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC),
        policy = { false },
    )

    private fun command(producer: RecordOnlyProducer) = RecordOnlyTransactionCommand(
        producer = producer, transactionId = txId, journalId = journalId, accountId = pocket,
        side = PocketSide.CREDIT, amount = BigDecimal("5.00"), currencyCode = "CZK",
        type = TransactionType.INTEREST, description = "Interest",
    )

    private fun conflicts(producer: String) = registry.get(MicrometerRecordOnlyMetrics.METRIC)
        .tag("producer", producer).tag("reason", "producer_conflict").counter().count()

    @Test
    fun `replay of producer A's transactionId by producer B is 409, row unchanged, producer_conflict +1`() {
        val stored = runBlocking { service.record(command(RecordOnlyProducer.INTEREST)) }.transaction
        val before = conflicts("billing")

        val refusal = runCatching { runBlocking { service.record(command(RecordOnlyProducer.BILLING)) } }
            .exceptionOrNull()

        assertThat(refusal).isInstanceOf(RecordOnlyRejectedException::class.java)
        assertThat(DomainExceptionMapper().toResponse(refusal as RecordOnlyRejectedException).status).isEqualTo(409)
        assertThat(rows).containsExactly(stored)
        assertThat(rows.single().recordOnlyProducer).isEqualTo(RecordOnlyProducer.INTEREST)
        assertThat(conflicts("billing")).isEqualTo(before + 1)
        assertThat(conflicts("interest")).isZero()
    }

    private class InMemoryRepo(private val rows: MutableList<Transaction>) : TransactionRepository {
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
