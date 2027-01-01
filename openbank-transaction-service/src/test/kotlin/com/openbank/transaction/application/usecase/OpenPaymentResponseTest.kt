// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.temporal.TemporalConfig
import com.openbank.transaction.application.port.`in`.InitiateTransactionCommand
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.domain.saga.SagaState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import jakarta.inject.Provider
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException

/** The request stops waiting while the payment is still open, for example because the ledger is down. */
class OpenPaymentResponseTest {
    private val stub = mockk<WorkflowStub> {
        every { start(any<UUID>()) } returns mockk()
        every { getResultAsync(any(), any(), SagaState::class.java) } returns
            CompletableFuture.failedFuture(TimeoutException("still running"))
    }
    private val client = mockk<WorkflowClient> {
        every { newUntypedWorkflowStub("PaymentWorkflow", any<WorkflowOptions>()) } returns stub
    }
    private val repository = mockk<TransactionRepository>()

    @Test
    fun `a payment that is still open when the wait ends is returned as PENDING`(): Unit = runBlocking {
        var saved: Transaction? = null
        coEvery { repository.findByIdempotencyKey(any()) } returns null
        coEvery { repository.save(any(), any()) } answers { firstArg<Transaction>().also { saved = it } }
        coEvery { repository.findById(any()) } answers { saved }

        val result = service().initiateTransaction(command())

        assertThat(result.status).isEqualTo(TransactionStatus.PENDING)
        coVerify(exactly = 0) { repository.update(any(), any()) }
    }

    private fun service() = TransactionService(
        repository,
        mockk<TransactionEventPublisher> { every { initiatedPayload(any()) } returns "{}" },
        mockk(),
        mockk<TemporalConfig> { every { taskQueue() } returns "openbank-payment-execution" },
        Provider { client },
        Clock.fixed(Instant.parse("2026-01-06T09:00:00Z"), ZoneOffset.UTC),
    ).also { subject ->
        subject.accountBookings = mockk {
            coEvery { context(any(), any(), any()) } returns null
            coEvery { requireTargetCreditable(any(), any()) } returns Unit
        }
    }

    private fun command() = InitiateTransactionCommand(
        idempotencyKey = "open-payment",
        type = TransactionType.TRANSFER,
        sourceAccountId = UUID.randomUUID(),
        targetAccountId = UUID.randomUUID(),
        amount = BigDecimal("10.00"),
        currencyCode = "CZK",
        description = "open payment",
        valueDate = LocalDate.of(2026, 1, 6),
        initiatedBy = UUID.randomUUID(),
    )
}
