// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.domain.money.Money
import com.openbank.libs.temporal.TemporalConfig
import com.openbank.transaction.application.port.`in`.ReverseTransactionCommand
import com.openbank.transaction.application.port.out.FxRatePort
import com.openbank.transaction.application.port.out.TransactionEventPublisher
import com.openbank.transaction.application.port.out.TransactionRepository
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.temporal.client.WorkflowClient
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class TransactionReverseStandingTest {
    @Test
    fun `reverse refuses an uncreditable refund before the original is reversed`(): Unit = runBlocking {
        val repository = mockk<TransactionRepository>()
        val source = UUID.randomUUID()
        val original = Transaction(
            id = UUID.randomUUID(),
            referenceNumber = "TXN202606010001",
            type = TransactionType.TRANSFER,
            sourceAccountId = source,
            targetAccountId = UUID.randomUUID(),
            amount = Money.of(BigDecimal("1250.50"), "CZK"),
            fxRate = null,
            baseAmount = Money.of(BigDecimal("1250.50"), "CZK"),
            status = TransactionStatus.COMPLETED,
            description = "Invoice settlement",
            valueDate = LocalDate.of(2026, 6, 1),
            bookingDate = LocalDate.of(2026, 6, 1),
            initiatedAt = Instant.parse("2026-01-06T09:00:00Z"),
            completedAt = Instant.parse("2026-01-06T09:00:00Z"),
            failedAt = null,
            failureReason = null,
            idempotencyKey = "orig-closed",
            version = 0L,
        )
        val command = ReverseTransactionCommand(original.id, "rev-idem-closed", "Customer requested return")
        coEvery { repository.findByIdempotencyKey(command.idempotencyKey) } returns null
        coEvery { repository.findById(original.id) } returns original
        val service = TransactionService(
            repository,
            mockk<TransactionEventPublisher>(),
            mockk<FxRatePort>(),
            mockk<TemporalConfig>(),
            mockk<WorkflowClient>(),
            Clock.systemUTC(),
        ).also { subject ->
            subject.accountBookings = mockk {
                coEvery { requireTargetCreditable(source, false) } throws
                    com.openbank.libs.domain.error.RuleViolation(
                        clientMessage = "The target account cannot receive a credit",
                        errorCode = com.openbank.transaction.domain.model.TransactionBookingErrorCode
                            .TARGET_ACCOUNT_NOT_CREDITABLE,
                    )
            }
        }

        assertThat(runCatching { service.reverseTransaction(command) }.exceptionOrNull())
            .isInstanceOf(com.openbank.libs.domain.error.RuleViolation::class.java)
        coVerify(exactly = 0) { repository.update(any(), any()) }
    }
}
