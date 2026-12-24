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
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.config.ConfiguredRecordOnlyPolicy
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

/**
 * Security review (ADR-0392): each producer records only its own transaction types. Allowed ->
 * recorded; anything else -> terminal 422 `type_not_allowed`, metric +1, ledger never read.
 */
class RecordOnlyTransactionTypeBindingTest {

    private val pocket = UUID.fromString("a1b2c3d4-3333-4abc-8def-0123456789ab")
    private val day = LocalDate.of(2026, 11, 30)
    private val rows = mutableListOf<Transaction>()
    private val registry = SimpleMeterRegistry()
    private var ledgerReads = 0

    private fun sideOf(type: TransactionType) =
        if (type == TransactionType.DEBIT) PocketSide.DEBIT else PocketSide.CREDIT

    private fun service(txId: UUID, producer: RecordOnlyProducer, side: PocketSide = PocketSide.CREDIT) =
        RecordOnlyTransactionService(
            transactionRepository = Repo(rows),
            ledgerJournals = object : LedgerJournalPort {
                override suspend fun findJournal(journalId: UUID): LedgerJournalView {
                    ledgerReads++
                    return LedgerJournalView(
                        id = journalId,
                        transactionId = txId,
                        status = "POSTED",
                        entryDate = day,
                        valueDate = day,
                        lines = listOf(LedgerJournalLineView(pocket, side.name, BigDecimal("1.00"), "CZK")),
                        originSubmitter = producer.ledgerSubmitter(),
                        synthetic = producer.syntheticOnly,
                    )
                }
            },
            eventPublisher = Payloads,
            metrics = MicrometerRecordOnlyMetrics(registry),
            clock = Clock.fixed(Instant.parse("2026-12-01T08:00:00Z"), ZoneOffset.UTC),
            policy = ConfiguredRecordOnlyPolicy(false, Optional.of(listOf("CREDIT:$pocket", "DEBIT:$pocket"))),
        )

    private fun command(producer: RecordOnlyProducer, type: TransactionType, txId: UUID) = RecordOnlyTransactionCommand(
        producer = producer, transactionId = txId, journalId = txId, accountId = pocket,
        side = sideOf(type), amount = BigDecimal("1.00"), currencyCode = "CZK",
        type = type, description = "posting",
    )

    @ParameterizedTest(name = "{0} may record {1}")
    @MethodSource("allowed")
    fun `each producer records its allowed types`(producer: RecordOnlyProducer, type: TransactionType) {
        val txId = UUID.randomUUID()
        val result = runBlocking { service(txId, producer, sideOf(type)).record(command(producer, type, txId)) }
        assertThat(result.created).isTrue()
        assertThat(result.transaction.type).isEqualTo(type)
        assertThat(result.transaction.isReversal).isEqualTo(type == TransactionType.REVERSAL)
    }

    @Test
    fun `the bindings are exactly the reviewed ones`() {
        assertThat(RecordOnlyProducer.INTEREST.allowedTypes).containsExactly(TransactionType.INTEREST)
        assertThat(RecordOnlyProducer.BILLING.allowedTypes)
            .containsExactlyInAnyOrder(TransactionType.FEE, TransactionType.REVERSAL)
        assertThat(RecordOnlyProducer.FACTORING.allowedTypes)
            .containsExactlyInAnyOrder(TransactionType.CREDIT, TransactionType.DEBIT)
        assertThat(RecordOnlyProducer.ofClientId("openbank-factoring")).isEqualTo(RecordOnlyProducer.FACTORING)
        // Settlement is deferred to #17837 (one journal, two customer pockets under one transactionId).
        assertThat(RecordOnlyProducer.entries)
            .containsExactly(RecordOnlyProducer.INTEREST, RecordOnlyProducer.BILLING, RecordOnlyProducer.FACTORING)
    }

    @ParameterizedTest(name = "{0} may NOT record {1}")
    @MethodSource("disallowed")
    fun `any other type is 422 type_not_allowed, nothing read or written, metric +1`(
        producer: RecordOnlyProducer,
        type: TransactionType,
    ) {
        val txId = UUID.randomUUID()
        val service = service(txId, producer) // registers every series at 0, as the bean does at boot
        val counter = registry.get(MicrometerRecordOnlyMetrics.METRIC)
            .tag("producer", producer.label).tag("reason", "type_not_allowed").counter()
        val before = counter.count()

        val refusal = runCatching { runBlocking { service.record(command(producer, type, txId)) } }
            .exceptionOrNull()

        assertThat(refusal).isInstanceOf(RecordOnlyRejectedException::class.java)
        refusal as RecordOnlyRejectedException
        assertThat(refusal.reason).isEqualTo(RecordOnlyFailureReason.TYPE_NOT_ALLOWED)
        assertThat(DomainExceptionMapper().toResponse(refusal).status).isEqualTo(422)
        assertThat(counter.count()).isEqualTo(before + 1)
        assertThat(ledgerReads).isZero()
        assertThat(rows).isEmpty()
    }

    companion object {
        @JvmStatic
        fun allowed(): List<Arguments> = RecordOnlyProducer.entries.flatMap { p ->
            p.allowedTypes.map { Arguments.of(p, it) }
        }

        @JvmStatic
        fun disallowed(): List<Arguments> = RecordOnlyProducer.entries.flatMap { p ->
            (TransactionType.entries - p.allowedTypes).map { Arguments.of(p, it) }
        }
    }

    private class Repo(private val rows: MutableList<Transaction>) : RecordOnlyTestRepository {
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
