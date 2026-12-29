// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.application.usecase

import com.openbank.libs.api.pagination.CursorEncoder
import com.openbank.transaction.application.port.`in`.ListTransactionsQuery
import com.openbank.transaction.application.port.out.TransactionRepository
import io.mockk.coVerify
import io.mockk.mockk
import io.temporal.client.WorkflowClient
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

/** What the account list accepts as a cursor before it reads anything (#20454). */
class TransactionListCursorTest {
    private val transactions = mockk<TransactionRepository>()
    private val service =
        TransactionService(transactions, mockk(), mockk(), mockk(), mockk<WorkflowClient>(), Clock.systemUTC())

    @Test
    fun `a malformed cursor is refused before anything is read`(): Unit = runBlocking {
        listOf("%%%", CursorEncoder.encode("not-a-transaction-id")).forEach { cursor ->
            val failure = runCatching {
                service.listTransactions(ListTransactionsQuery(UUID.randomUUID(), limit = 2, afterCursor = cursor))
            }.exceptionOrNull()

            assertThat(failure).describedAs(cursor).isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("Invalid transaction cursor")
        }
        coVerify(exactly = 0) { transactions.findByAccountId(any(), any(), any()) }
    }
}
