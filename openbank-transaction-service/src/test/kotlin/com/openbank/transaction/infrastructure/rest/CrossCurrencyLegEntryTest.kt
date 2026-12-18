// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.domain.money.Money
import com.openbank.transaction.application.usecase.PaymentJournalFactory
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionStatus
import com.openbank.transaction.domain.model.TransactionType
import com.openbank.transaction.infrastructure.persistence.repository.PanacheTransactionRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class CrossCurrencyLegEntryTest {

    @Test
    fun `account search reports the same pocket amounts and directions as the journal`(): Unit = runBlocking {
        val accountId = UUID.randomUUID()
        val date = LocalDate.parse("2026-09-07")
        val exchange = Transaction(
            id = UUID.randomUUID(),
            referenceNumber = "EXCHANGE-1",
            type = TransactionType.TRANSFER,
            sourceAccountId = accountId,
            targetAccountId = accountId,
            amount = Money.of("10.00", "EUR"),
            fxRate = null,
            baseAmount = Money.of("251.40", "CZK"),
            status = TransactionStatus.COMPLETED,
            description = null,
            valueDate = date,
            bookingDate = date,
            initiatedAt = Instant.EPOCH,
            completedAt = Instant.EPOCH,
            failedAt = null,
            failureReason = null,
            idempotencyKey = "exchange-test",
            version = 1,
        )
        val ordinary = exchange.copy(
            id = UUID.randomUUID(),
            type = TransactionType.DEBIT,
            targetAccountId = null,
            amount = exchange.baseAmount,
        )
        val repository = mockk<PanacheTransactionRepository>()
        coEvery { repository.search(match { it.accountId == accountId }) } returns listOf(exchange, ordinary)
        val resource = TransactionResource(mockk(), repository, mockk(), mockk(), mockk())

        resource.searchTransactions(
            accountId, null, null, null, null, null, "COMPLETED", null, null, null, null, null, 50, 0,
        ).use { response ->
            val rows = ((response.entity as Map<*, *>)["data"] as List<*>).filterIsInstance<TransactionResponse>()
            val journalLegs = PaymentJournalFactory.buildLines(exchange).filter { it.subAccountId == accountId }
            val expected = journalLegs.map { leg ->
                ExchangeLegResponse(leg.currencyCode, leg.amount, if (leg.side == "DEBIT") "DBIT" else "CRDT")
            }

            assertThat(rows).hasSize(2)
            assertThat(rows[0].exchangeLegs).containsExactlyElementsOf(expected)
            assertThat(rows[0].amount).isEqualByComparingTo(exchange.amount.amount)
            assertThat(rows[1].exchangeLegs).isNull()
        }
    }
}
