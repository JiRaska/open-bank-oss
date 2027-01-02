// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.domain.error.ResourceConflictException
import com.openbank.libs.domain.money.Money
import com.openbank.transaction.application.port.`in`.InitiateTransactionCommand
import com.openbank.transaction.application.port.`in`.ReverseTransactionCommand
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import jakarta.persistence.PersistenceException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** An idempotency key names one request: only that request may read the stored transaction back. */
class TransactionReplayBindingTest {
    private val transactionRepository = mockk<TransactionRepository>()
    private val eventPublisher = mockk<TransactionEventPublisher>()
    private val workflowClient = mockk<WorkflowClient>()
    private val service = TransactionService(
        transactionRepository,
        eventPublisher,
        mockk(),
        mockk(),
        workflowClient,
        Clock.fixed(Instant.parse("2026-01-06T09:00:00Z"), ZoneOffset.UTC),
    ).also { subject ->
        subject.accountBookings = mockk {
            coEvery { context(any(), any(), any()) } returns null
            coEvery { requireTargetCreditable(any(), any()) } returns Unit
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["type", "source", "target", "amount", "currency", "party", "reversal", "settlement"])
    fun `a key holding a different request is a conflict, sequentially and in a race`(field: String): Unit =
        runBlocking {
            val command = initiateCommand()
            val held = replayOf(command)
            val existing = when (field) {
                "type" -> held.copy(type = TransactionType.DEBIT)
                "source" -> held.copy(sourceAccountId = UUID.randomUUID())
                "target" -> held.copy(targetAccountId = UUID.randomUUID())
                "amount" -> held.copy(amount = Money.of(BigDecimal("0.01"), "CZK"))
                "currency" -> held.copy(amount = Money.of(BigDecimal("1250.50"), "EUR"))
                "reversal" -> held.copy(reversalOf = UUID.randomUUID())
                "settlement" -> held.copy(baseAmount = Money.of(BigDecimal("50.00"), "EUR"))
                else -> held.copy(initiatedByPartyId = UUID.randomUUID())
            }
            coEvery { transactionRepository.findByIdempotencyKey(command.idempotencyKey) } returnsMany
                listOf(existing, null, existing)
            val conflict = SQLException(
                "duplicate key violates unique constraint \"pk_transaction_idempotency_keys\"",
                "23505",
            )
            every { eventPublisher.initiatedPayload(any()) } returns "{}"
            coEvery { transactionRepository.save(any(), any()) } throws PersistenceException(conflict)

            repeat(2) {
                val failure = runCatching { service.initiateTransaction(command) }.exceptionOrNull()
                assertThat(failure).isInstanceOf(ResourceConflictException::class.java)
            }
            verify(exactly = 0) { workflowClient.newWorkflowStub(any<Class<*>>(), any<WorkflowOptions>()) }
        }

    @Test
    fun `a replay with a wider amount scale is still the same request`(): Unit = runBlocking {
        val command = initiateCommand()
        val existing = replayOf(command)
        coEvery { transactionRepository.findByIdempotencyKey(command.idempotencyKey) } returns existing

        val replayed = service.initiateTransaction(command.copy(amount = BigDecimal("1250.500000")))

        assertThat(replayed).isEqualTo(existing)
    }

    @Test
    fun `a fixed settlement amount must repeat, a rate-derived one need not`(): Unit = runBlocking {
        val command = initiateCommand().copy(settlementCurrencyCode = "EUR")
        val existing = replayOf(command).copy(baseAmount = Money.of(BigDecimal("50.00"), "EUR"))
        coEvery { transactionRepository.findByIdempotencyKey(command.idempotencyKey) } returns existing

        assertThat(service.initiateTransaction(command)).isEqualTo(existing)
        assertThat(service.initiateTransaction(command.copy(settlementAmount = BigDecimal("50")))).isEqualTo(existing)
        val failure = runCatching {
            service.initiateTransaction(command.copy(settlementAmount = BigDecimal("49.99")))
        }.exceptionOrNull()
        assertThat(failure).isInstanceOf(ResourceConflictException::class.java)
    }

    @Test
    fun `with a fixed settlement amount a repriced retry is still the same request`(): Unit = runBlocking {
        val command = initiateCommand().copy(settlementCurrencyCode = "EUR", settlementAmount = BigDecimal("50.00"))
        val existing = replayOf(command).copy(baseAmount = Money.of(BigDecimal("50.00"), "EUR"))
        coEvery { transactionRepository.findByIdempotencyKey(command.idempotencyKey) } returns existing

        val replayed = service.initiateTransaction(command.copy(amount = BigDecimal("1249.10")))

        assertThat(replayed).isEqualTo(existing)
    }

    @Test
    fun `a reversal key holding anything but that reversal is a conflict`(): Unit = runBlocking {
        val originalId = UUID.randomUUID()
        val command = ReverseTransactionCommand(originalId, "rev-idem-held", "duplicate")
        coEvery { transactionRepository.findById(originalId) } returns null
        listOf(
            transaction(idempotencyKey = command.idempotencyKey),
            transaction(idempotencyKey = command.idempotencyKey).copy(
                type = TransactionType.REVERSAL,
                isReversal = true,
                reversalOf = UUID.randomUUID(),
            ),
        ).forEach { held ->
            coEvery { transactionRepository.findByIdempotencyKey(command.idempotencyKey) } returns held
            val failure = runCatching { service.reverseTransaction(command) }.exceptionOrNull()
            assertThat(failure).isInstanceOf(IllegalStateException::class.java)
        }
        coVerify(exactly = 0) { transactionRepository.update(any(), any()) }
    }

    private fun initiateCommand() = InitiateTransactionCommand(
        idempotencyKey = "txn-idem-1",
        type = TransactionType.TRANSFER,
        sourceAccountId = UUID.randomUUID(),
        targetAccountId = UUID.randomUUID(),
        amount = BigDecimal("1250.50"),
        currencyCode = "CZK",
        description = "Invoice settlement",
        valueDate = LocalDate.of(2026, 6, 1),
        initiatedBy = UUID.randomUUID(),
    )

    private fun replayOf(command: InitiateTransactionCommand): Transaction {
        val amount = Money.of(command.amount.setScale(2), command.currencyCode)
        return transaction(command.idempotencyKey)
            .copy(
                type = command.type,
                sourceAccountId = command.sourceAccountId,
                targetAccountId = command.targetAccountId,
                amount = amount,
                baseAmount = amount,
            )
    }

    private fun transaction(idempotencyKey: String): Transaction = Transaction(
        id = UUID.randomUUID(),
        referenceNumber = "TXN202606010001",
        type = TransactionType.TRANSFER,
        sourceAccountId = UUID.randomUUID(),
        targetAccountId = UUID.randomUUID(),
        amount = Money.of(BigDecimal("1250.50"), "CZK"),
        fxRate = null,
        baseAmount = Money.of(BigDecimal("1250.50"), "CZK"),
        status = TransactionStatus.PENDING,
        description = "Invoice settlement",
        valueDate = LocalDate.of(2026, 6, 1),
        bookingDate = LocalDate.of(2026, 6, 1),
        initiatedAt = Instant.now(),
        completedAt = null,
        failedAt = null,
        failureReason = null,
        idempotencyKey = idempotencyKey,
        version = 0L,
    )
}
