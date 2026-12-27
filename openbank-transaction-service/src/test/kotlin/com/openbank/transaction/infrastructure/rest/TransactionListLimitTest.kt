// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.transaction.application.port.`in`.ListTransactionsQuery
import com.openbank.transaction.application.port.`in`.TransactionUseCase
import com.openbank.transaction.infrastructure.persistence.repository.MerchantCatalogRepository
import com.openbank.transaction.infrastructure.persistence.repository.MerchantLocationRepository
import com.openbank.transaction.infrastructure.persistence.repository.TransactionCategoryOverrideRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** What `limit` accepts on the account list (#20454). */
class TransactionListLimitTest {
    private val useCase = mockk<TransactionUseCase>()
    private val catalog = mockk<MerchantCatalogRepository>()
    private val overrides = mockk<TransactionCategoryOverrideRepository>()
    private val locations = mockk<MerchantLocationRepository>()
    private val resource = TransactionResource(useCase, mockk(), catalog, overrides, locations)

    @Test
    fun `a limit below 1 is a bad request and reads nothing`(): Unit = runBlocking {
        listOf(0, -1, Int.MIN_VALUE).forEach { limit ->
            val failure = runCatching { resource.listTransactions(UUID.randomUUID(), limit, null) }.exceptionOrNull()

            assertThat(failure).describedAs("limit $limit").isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("query parameter 'limit' must be at least 1")
        }
        coVerify(exactly = 0) { useCase.listTransactions(any()) }
    }

    @Test
    fun `a limit up to the bound is used as sent and a larger one is served as the bound`(): Unit = runBlocking {
        val asked = mutableListOf<ListTransactionsQuery>()
        coEvery { useCase.listTransactions(capture(asked)) } answers {
            CursorPage(emptyList(), PageInfo(limit = asked.last().limit, hasNextPage = false))
        }
        coEvery { catalog.findByDescriptors(any()) } returns emptyMap()
        coEvery { overrides.findFor(any(), any()) } returns emptyMap()
        coEvery { locations.findByKeys(any()) } returns emptyMap()

        val served = listOf(1, 200, 201, Int.MAX_VALUE).map { limit ->
            val page = resource.listTransactions(UUID.randomUUID(), limit, null).entity as CursorPage<*>
            page.pagination.limit
        }

        assertThat(asked.map { it.limit }).containsExactly(1, 200, 200, 200)
        assertThat(served).containsExactly(1, 200, 200, 200)
    }
}
