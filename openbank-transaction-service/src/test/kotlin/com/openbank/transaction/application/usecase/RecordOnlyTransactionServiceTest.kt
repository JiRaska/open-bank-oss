// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.out.LedgerJournalLineView
import com.openbank.transaction.application.port.out.LedgerJournalPort
import com.openbank.transaction.application.port.out.LedgerJournalUnavailableException
import com.openbank.transaction.application.port.out.LedgerJournalView
import com.openbank.transaction.application.port.out.RecordOnlyMetricsPort
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0392 record-only. Every refusal is asserted for its reason AND its metric, and every test
 * asserts the service never reached a posting path (the ledger fake has no posting method, and the
 * only write is the repository row with a `completed` outbox message).
 */
class RecordOnlyTransactionServiceTest {

    private val pocket = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val journalId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val txId: UUID = UUID.nameUUIDFromBytes("interest:cap:2026-11".toByteArray()) // v3, historical shape
    private val entryDate = LocalDate.of(2026, 11, 30)
    private val clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC)

    private val repo = FakeRepo()
    private val ledger = FakeLedger()
    private val metrics = FakeMetrics()
    private val service = RecordOnlyTransactionService(repo, ledger, FakePublisher(), metrics, clock)

    private fun command(
        producer: RecordOnlyProducer = RecordOnlyProducer.INTEREST,
        amount: String = "12.34",
        side: PocketSide = PocketSide.CREDIT,
        currency: String = "CZK",
        id: UUID = txId,
    ) = RecordOnlyTransactionCommand(
        producer = producer,
        transactionId = id,
        journalId = journalId,
        accountId = pocket,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = currency,
        type = TransactionType.INTEREST,
        description = "Interest November",
    )

    private fun journal(
        status: String = "POSTED",
        transactionId: UUID = txId,
        lineAmount: String = "12.340",
        lineSide: String = "CREDIT",
        lineCurrency: String = "CZK",
        subAccount: UUID? = pocket,
    ) = LedgerJournalView(
        id = journalId,
        transactionId = transactionId,
        status = status,
        entryDate = entryDate,
        valueDate = entryDate,
        lines = listOf(
            LedgerJournalLineView(null, "DEBIT", BigDecimal(lineAmount), lineCurrency),
            LedgerJournalLineView(subAccount, lineSide, BigDecimal(lineAmount), lineCurrency),
        ),
    )

    private fun rejected(block: suspend () -> Unit): RecordOnlyRejectedException {
        var caught: RecordOnlyRejectedException? = null
        assertThatThrownBy { runBlocking { block() } }
            .isInstanceOf(RecordOnlyRejectedException::class.java)
            .satisfies({ caught = it as RecordOnlyRejectedException })
        return caught!!
    }

    @Test
    fun `records a COMPLETED transaction dated by the journal, keyed by the producer id`(): Unit = runBlocking {
        ledger.journal = journal()
        val result = service.record(command())

        assertThat(result.created).isTrue()
        val tx = result.transaction
        assertThat(tx.id).isEqualTo(txId)
        assertThat(tx.status).isEqualTo(TransactionStatus.COMPLETED)
        assertThat(tx.bookingDate).isEqualTo(entryDate)
        assertThat(tx.valueDate).isEqualTo(entryDate)
        assertThat(tx.targetAccountId).isEqualTo(pocket)
        assertThat(tx.sourceAccountId).isNull()
        assertThat(tx.recordOnlyProducer).isEqualTo(RecordOnlyProducer.INTEREST)
        assertThat(tx.ledgerJournalId).isEqualTo(journalId)
        assertThat(tx.idempotencyKey).isEqualTo("record-only:$txId")
        assertThat(repo.outbox.single().eventType).isEqualTo("openbank.transactions.transaction.completed")
        assertThat(metrics.calls).isEmpty()
    }

    @Test
    fun `an identical replay returns the existing row without reading the ledger`(): Unit = runBlocking {
        ledger.journal = journal()
        service.record(command())
        ledger.journal = null
        ledger.reads = 0

        val replay = service.record(command())

        assertThat(replay.created).isFalse()
        assertThat(replay.transaction.id).isEqualTo(txId)
        assertThat(ledger.reads).isZero()
        assertThat(repo.rows).hasSize(1)
    }

    @Test
    fun `double record with different facts is a terminal fact conflict`(): Unit = runBlocking {
        ledger.journal = journal()
        service.record(command())

        val e = rejected { service.record(command(amount = "99.00")) }
        assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.FACT_CONFLICT)
        assertThat(repo.rows).hasSize(1)
        assertThat(metrics.calls).containsExactly(RecordOnlyProducer.INTEREST to RecordOnlyFailureReason.FACT_CONFLICT)
    }

    @Test
    fun `a replay of the same id by another producer is a producer conflict`(): Unit = runBlocking {
        ledger.journal = journal()
        service.record(command())

        val e = rejected { service.record(command(producer = RecordOnlyProducer.BILLING)) }
        assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.PRODUCER_CONFLICT)
        assertThat(repo.rows.single().recordOnlyProducer).isEqualTo(RecordOnlyProducer.INTEREST)
        assertThat(metrics.calls).containsExactly(RecordOnlyProducer.BILLING to RecordOnlyFailureReason.PRODUCER_CONFLICT)
    }

    @Test
    fun `an id already owned by a transaction this service posted is a conflict`(): Unit = runBlocking {
        ledger.journal = journal()
        repo.rows += repo.foreign(txId)
        val e = rejected { service.record(command()) }
        assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.FACT_CONFLICT)
    }

    @Test
    fun `ledger 404 is retryable and records nothing`() {
        ledger.journal = null
        val e = rejected { service.record(command()) }
        assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.JOURNAL_NOT_FOUND)
        assertThat(e.reason.retryable).isTrue()
        assertThat(repo.rows).isEmpty()
        assertThat(metrics.calls).containsExactly(RecordOnlyProducer.INTEREST to RecordOnlyFailureReason.JOURNAL_NOT_FOUND)
    }

    @Test
    fun `ledger 5xx is retryable and records nothing`() {
        ledger.failure = LedgerJournalUnavailableException("ledger answered 503")
        val e = rejected { service.record(command()) }
        assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.LEDGER_UNAVAILABLE)
        assertThat(e.reason.retryable).isTrue()
        assertThat(repo.rows).isEmpty()
    }

    @Test
    fun `a PENDING journal is retryable, a REVERSED one terminal`() {
        ledger.journal = journal(status = "PENDING")
        assertThat(rejected { service.record(command()) }.reason).isEqualTo(RecordOnlyFailureReason.JOURNAL_NOT_POSTED)
        ledger.journal = journal(status = "REVERSED")
        assertThat(rejected { service.record(command()) }.reason).isEqualTo(RecordOnlyFailureReason.JOURNAL_MISMATCH)
        assertThat(repo.rows).isEmpty()
    }

    @Test
    fun `every mismatch is terminal and records nothing`() {
        val mismatches = listOf(
            journal(transactionId = UUID.nameUUIDFromBytes("other".toByteArray())),
            journal(lineAmount = "12.35"),
            journal(lineSide = "DEBIT"),
            journal(lineCurrency = "EUR"),
            journal(subAccount = UUID.randomUUID()),
            journal(subAccount = null),
        )
        mismatches.forEach { j ->
            ledger.journal = j
            val e = rejected { service.record(command()) }
            assertThat(e.reason).describedAs("journal %s", j).isEqualTo(RecordOnlyFailureReason.JOURNAL_MISMATCH)
            assertThat(e.reason.retryable).isFalse()
        }
        assertThat(repo.rows).isEmpty()
        assertThat(metrics.calls).hasSize(mismatches.size)
    }

    @Test
    fun `the amount is matched in the line currency, never in baseAmount`() {
        // A EUR pocket line whose base (CZK) amount equals the request must not match a CZK request.
        ledger.journal = journal(lineCurrency = "EUR")
        assertThat(rejected { service.record(command(currency = "CZK")) }.reason)
            .isEqualTo(RecordOnlyFailureReason.JOURNAL_MISMATCH)
    }

    @Test
    fun `a random v4 id is refused before anything is read`() {
        assertThatThrownBy { runBlocking { service.record(command(id = UUID.randomUUID())) } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(ledger.reads).isZero()
    }

    @Test
    fun `a debit of the pocket records the pocket as source`(): Unit = runBlocking {
        ledger.journal = journal(lineSide = "DEBIT")
        val tx = service.record(command(side = PocketSide.DEBIT)).transaction
        assertThat(tx.sourceAccountId).isEqualTo(pocket)
        assertThat(tx.targetAccountId).isNull()
    }

    private class FakeLedger : LedgerJournalPort {
        var journal: LedgerJournalView? = null
        var failure: RuntimeException? = null
        var reads = 0
        override suspend fun findJournal(journalId: UUID): LedgerJournalView? {
            reads++
            failure?.let { throw it }
            return journal
        }
    }

    private class FakeMetrics : RecordOnlyMetricsPort {
        val calls = mutableListOf<Pair<RecordOnlyProducer, RecordOnlyFailureReason>>()
        override fun failure(producer: RecordOnlyProducer, reason: RecordOnlyFailureReason) {
            calls += producer to reason
        }
    }

    private class FakePublisher : TransactionEventPublisher {
        override fun initiatedPayload(transaction: Transaction) = error("record-only must never emit initiated")
        override fun completedPayload(transaction: Transaction) = "{\"id\":\"${transaction.id}\"}"
        override fun failedPayload(transaction: Transaction, reason: String) = error("unexpected")
        override fun reversedPayload(transaction: Transaction, reason: String) = error("unexpected")
        override fun settledPayload(transaction: Transaction, journalId: UUID) = error("unexpected")
    }

    private class FakeRepo : TransactionRepository {
        val rows = mutableListOf<Transaction>()
        val outbox = mutableListOf<OutboxMessage>()
        override suspend fun findById(id: UUID) = rows.firstOrNull { it.id == id }
        override suspend fun findByIdempotencyKey(key: String) = rows.firstOrNull { it.idempotencyKey == key }
        override suspend fun findByAccountId(accountId: UUID, limit: Int, afterId: UUID?) = rows
        override suspend fun save(transaction: Transaction, outboxMessage: OutboxMessage): Transaction {
            rows += transaction
            outbox += outboxMessage
            return transaction
        }
        override suspend fun update(transaction: Transaction) = error("record-only never updates")
        override suspend fun update(transaction: Transaction, outboxMessage: OutboxMessage) =
            error("record-only never updates")
        override suspend fun countStuckSagas(olderThan: Instant) = 0L

        fun foreign(id: UUID) = Transaction(
            id = id, referenceNumber = "TXN1", type = TransactionType.TRANSFER, sourceAccountId = null,
            targetAccountId = null, amount = com.openbank.libs.domain.money.Money.of(BigDecimal("1.00"), "CZK"),
            fxRate = null, baseAmount = com.openbank.libs.domain.money.Money.of(BigDecimal("1.00"), "CZK"),
            status = TransactionStatus.COMPLETED, description = null, valueDate = LocalDate.EPOCH,
            bookingDate = LocalDate.EPOCH, initiatedAt = Instant.EPOCH, completedAt = null, failedAt = null,
            failureReason = null, idempotencyKey = "other", version = 0,
        )
    }
}
