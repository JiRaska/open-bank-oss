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
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0392 delivery check: a journal (or its pocket line) that contradicts the request is a terminal
 * 422 with reason `ledger_mismatch`, writes nothing, and adds exactly one
 * `openbank_record_only_failures_total{reason="ledger_mismatch"}` — through the real Micrometer
 * adapter and the shared DomainExceptionMapper.
 */
class RecordOnlyTransactionLedgerMismatchTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("mismatches")
    fun `a contradicting journal is 422 ledger_mismatch, records nothing, metric +1`(
        case: String,
        journal: LedgerJournalView,
    ) {
        val rows = mutableListOf<Transaction>()
        val registry = SimpleMeterRegistry()
        val service = RecordOnlyTransactionService(
            transactionRepository = Repo(rows),
            ledgerJournals = object : LedgerJournalPort {
                override suspend fun findJournal(journalId: UUID) = journal
            },
            eventPublisher = Payloads,
            metrics = MicrometerRecordOnlyMetrics(registry),
            clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC),
            policy = { false },
        )
        fun mismatches() = registry.get(MicrometerRecordOnlyMetrics.METRIC)
            .tag("producer", "interest").tag("reason", "ledger_mismatch").counter().count()
        val before = mismatches()

        val refusal = runCatching { runBlocking { service.record(COMMAND) } }.exceptionOrNull()

        assertThat(refusal).describedAs(case).isInstanceOf(RecordOnlyRejectedException::class.java)
        refusal as RecordOnlyRejectedException
        assertThat(refusal.reason).isEqualTo(RecordOnlyFailureReason.LEDGER_MISMATCH)
        assertThat(refusal.reason.label).isEqualTo("ledger_mismatch")
        assertThat(refusal.reason.retryable).isFalse()
        assertThat(DomainExceptionMapper().toResponse(refusal).status).isEqualTo(422)
        assertThat(rows).isEmpty()
        assertThat(mismatches()).isEqualTo(before + 1)
    }

    companion object {
        private val TX = UUID.fromString("7c2e9a40-1111-4abc-8def-0123456789ab")
        private val JOURNAL = UUID.fromString("7c2e9a40-2222-4abc-8def-0123456789ab")
        private val POCKET = UUID.fromString("7c2e9a40-3333-4abc-8def-0123456789ab")
        private val DAY = LocalDate.of(2026, 11, 30)

        private val COMMAND = RecordOnlyTransactionCommand(
            producer = RecordOnlyProducer.INTEREST, transactionId = TX, journalId = JOURNAL,
            accountId = POCKET, side = PocketSide.CREDIT, amount = BigDecimal("12.34"),
            currencyCode = "CZK", type = TransactionType.INTEREST, description = "Interest",
        )

        private fun journal(
            status: String = "POSTED",
            transactionId: UUID = TX,
            subAccount: UUID? = POCKET,
            side: String = "CREDIT",
            amount: String = "12.34",
            currency: String = "CZK",
        ) = LedgerJournalView(
            id = JOURNAL,
            transactionId = transactionId,
            status = status,
            entryDate = DAY,
            valueDate = DAY,
            lines = listOf(
                LedgerJournalLineView(null, if (side == "CREDIT") "DEBIT" else "CREDIT", BigDecimal(amount), currency),
                LedgerJournalLineView(subAccount, side, BigDecimal(amount), currency),
            ),
        )

        @JvmStatic
        fun mismatches(): List<Arguments> = listOf(
            Arguments.of("entry transactionId differs", journal(transactionId = UUID.randomUUID())),
            Arguments.of("pocket line amount differs", journal(amount = "12.35")),
            Arguments.of("pocket line side differs", journal(side = "DEBIT")),
            // Amount equal but in another currency: the match is in currencyCode, never baseAmount.
            Arguments.of("pocket line currency differs", journal(currency = "EUR")),
            Arguments.of("no line on this pocket", journal(subAccount = UUID.randomUUID())),
            Arguments.of("pocket only on a non-deposit leg", journal(subAccount = null)),
            Arguments.of("journal REVERSED", journal(status = "REVERSED")),
        )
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
