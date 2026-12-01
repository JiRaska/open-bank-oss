// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.port.out.BookedMovementReadPort
import com.openbank.balance.domain.model.BookedMovement
import com.openbank.balance.infrastructure.client.AccountServiceClient
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class BalanceMovementsResourceTest {

    private class Recording : BookedMovementReadPort {
        var lastLimit = -1
        var lastOffset = -1
        override suspend fun listBookedMovements(
            accountId: UUID,
            currency: String,
            from: LocalDate,
            to: LocalDate,
            limit: Int,
            offset: Int,
        ): List<BookedMovement> {
            lastLimit = limit
            lastOffset = offset
            return listOf(BookedMovement(UUID.randomUUID(), UUID.randomUUID(), from, BigDecimal("-99.0000")))
        }
    }

    private val d1 = LocalDate.of(2026, 11, 1)
    private val d2 = LocalDate.of(2026, 11, 30)

    @Test
    fun `missing or inverted window is a 400, never a 500`(): Unit = runBlocking {
        val sut = BalanceMovementsResource(Recording(), mockk<AccountServiceClient>())
        val acct = UUID.randomUUID()
        assertThat(sut.listMovements(acct, "CZK", null, d2, null, null, null).status).isEqualTo(400)
        assertThat(sut.listMovements(acct, "CZK", d1, null, null, null, null).status).isEqualTo(400)
        assertThat(sut.listMovements(acct, "CZK", d2, d1, null, null, null).status).isEqualTo(400)
    }

    @Test
    fun `page size is coerced into the bounded range and the postings are returned`(): Unit = runBlocking {
        val port = Recording()
        val sut = BalanceMovementsResource(port, mockk<AccountServiceClient>())
        val ok = sut.listMovements(UUID.randomUUID(), "CZK", d1, d2, 1_000_000, -5, null)
        assertThat(ok.status).isEqualTo(200)
        assertThat(port.lastLimit).isEqualTo(1000)
        assertThat(port.lastOffset).isEqualTo(0)
        @Suppress("UNCHECKED_CAST")
        val body = ok.entity as Map<String, List<BookedMovement>>
        assertThat(body.getValue("movements")).hasSize(1)
    }
}
