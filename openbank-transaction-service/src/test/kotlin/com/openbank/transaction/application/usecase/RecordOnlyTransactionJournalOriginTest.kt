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
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0392 review item 2: the journal must have been posted by the calling producer, read from
 * the ledger's authenticated `origin.submitter`.
 */
class RecordOnlyTransactionJournalOriginTest {

    private val pocket = UUID.fromString("0a1b2c3d-3333-4abc-8def-0123456789ab")
    private val day = LocalDate.of(2026, 11, 30)
    private val rows = mutableListOf<Transaction>()
    private val registry = SimpleMeterRegistry()

    private fun service(txId: UUID, submitter: String?, requireOrigin: Boolean, failSave: Boolean = false) =
        RecordOnlyTransactionService(
            transactionRepository = Repo(rows, failSave),
            ledgerJournals = object : LedgerJournalPort {
                override suspend fun findJournal(journalId: UUID) = LedgerJournalView(
                    id = journalId,
                    transactionId = txId,
                    status = "POSTED",
                    entryDate = day,
                    valueDate = day,
                    lines = listOf(LedgerJournalLineView(pocket, "DEBIT", BigDecimal("9.00"), "CZK")),
                    originSubmitter = submitter,
                )
            },
            eventPublisher = Payloads,
            metrics = MicrometerRecordOnlyMetrics(registry),
            clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC),
            policy = { requireOrigin },
        )

    private fun billingFee(txId: UUID) = RecordOnlyTransactionCommand(
        producer = RecordOnlyProducer.BILLING, transactionId = txId, journalId = txId, accountId = pocket,
        side = PocketSide.DEBIT, amount = BigDecimal("9.00"), currencyCode = "CZK",
        type = TransactionType.FEE, description = "Monthly fee",
    )

    private fun count(reason: String) = registry.get(MicrometerRecordOnlyMetrics.METRIC)
        .tag("producer", "billing").tag("reason", reason).counter().count()

    private fun refusal(txId: UUID, submitter: String?, requireOrigin: Boolean): RecordOnlyRejectedException {
        val svc = service(txId, submitter, requireOrigin)
        return runCatching {
            runBlocking { svc.record(billingFee(txId)) }
        }.exceptionOrNull() as RecordOnlyRejectedException
    }

    @Test
    fun `billing recording a journal another service posted is 422 journal_not_owned, flag or not`() {
        listOf(false, true).forEach { requireOrigin ->
            val e = refusal(UUID.randomUUID(), "service-account-openbank-settlement", requireOrigin)
            assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.JOURNAL_NOT_OWNED)
            assertThat(e.reason.label).isEqualTo("journal_not_owned")
            assertThat(DomainExceptionMapper().toResponse(e).status).isEqualTo(422)
        }
        assertThat(count("journal_not_owned")).isEqualTo(2.0)
        assertThat(rows).isEmpty()
    }

    @Test
    fun `the producer's own journal is recorded and counts nothing`() {
        val txId = UUID.randomUUID()
        val svc = service(txId, "service-account-openbank-billing", requireOrigin = true)
        assertThat(runBlocking { svc.record(billingFee(txId)) }.created).isTrue()
        assertThat(count("journal_origin_missing")).isZero()
        assertThat(count("journal_not_owned")).isZero()
    }

    @Test
    fun `no origin while not required is recorded and counted as journal_origin_missing`() {
        val txId = UUID.randomUUID()
        val svc = service(txId, null, requireOrigin = false)
        assertThat(runBlocking { svc.record(billingFee(txId)) }.created).isTrue()
        assertThat(count("journal_origin_missing")).isEqualTo(1.0)
        assertThat(rows).hasSize(1)
    }

    @Test
    fun `no origin is NOT counted when the save fails, only an accepted record is`() {
        val txId = UUID.randomUUID()
        val svc = service(txId, null, requireOrigin = false, failSave = true)
        val thrown = runCatching { runBlocking { svc.record(billingFee(txId)) } }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(count("journal_origin_missing")).isZero()
        assertThat(rows).isEmpty()
    }

    @Test
    fun `no origin once required is 422 journal_not_owned`() {
        val e = refusal(UUID.randomUUID(), null, requireOrigin = true)
        assertThat(e.reason).isEqualTo(RecordOnlyFailureReason.JOURNAL_NOT_OWNED)
        assertThat(DomainExceptionMapper().toResponse(e).status).isEqualTo(422)
        assertThat(count("journal_origin_missing")).isZero()
        assertThat(rows).isEmpty()
    }

    private class Repo(private val rows: MutableList<Transaction>, private val failSave: Boolean = false) :
        TransactionRepository {
        override suspend fun findById(id: UUID) = rows.firstOrNull { it.id == id }
        override suspend fun findByIdempotencyKey(key: String) = rows.firstOrNull { it.idempotencyKey == key }
        override suspend fun findByAccountId(accountId: UUID, limit: Int, afterId: UUID?) = rows.toList()
        override suspend fun save(transaction: Transaction, outboxMessage: OutboxMessage): Transaction {
            check(!failSave) { "database unavailable" }
            return transaction.also { rows += it }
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
