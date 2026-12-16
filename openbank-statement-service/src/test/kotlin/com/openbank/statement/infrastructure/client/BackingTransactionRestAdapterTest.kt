// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.client

import com.openbank.statement.domain.model.CreditDebit
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.helpers.test.UniAssertSubscriber
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Only a transaction in the pocket's own currency backs a posting to that pocket. */
class BackingTransactionRestAdapterTest {

    @Test
    fun `only a COMPLETED transaction in the pocket currency backs it, never one with no status or currency`() {
        val rows = listOf(
            TransactionDto(id = "czk", currencyCode = "CZK", status = "COMPLETED"),
            TransactionDto(id = "eur-payment", currencyCode = "EUR", status = "COMPLETED"),
            TransactionDto(
                id = "eur-exchange",
                currencyCode = "EUR",
                status = "COMPLETED",
                exchangeLegs = listOf(
                    ExchangeLegDto("CZK", BigDecimal("251.40"), CreditDebit.DBIT),
                    ExchangeLegDto("EUR", BigDecimal("10.00"), CreditDebit.CRDT),
                ),
            ),
            TransactionDto(id = "no-ccy", currencyCode = null, status = "COMPLETED"),
            TransactionDto(id = null, currencyCode = "CZK", status = "COMPLETED"),
            TransactionDto(id = "no-status", currencyCode = "CZK", status = null),
            TransactionDto(id = "processing", currencyCode = "CZK", status = "PROCESSING"),
        )
        val client = object : TransactionRestClient {
            override fun searchByAccount(
                accountId: UUID,
                dateFrom: String,
                dateTo: String,
                status: String,
                limit: Int,
                offset: Int,
            ) = Uni.createFrom().item(TransactionSearchResponse(rows.drop(offset).take(limit)))
        }
        val ids = BackingTransactionRestAdapter(client)
            .completedTransactionIds(
                UUID.randomUUID(),
                "CZK",
                LocalDate.parse("2026-11-01"),
                LocalDate.parse("2026-11-30"),
            )
            .subscribe().withSubscriber(UniAssertSubscriber.create()).awaitItem().item
        assertThat(ids).containsExactlyInAnyOrder("czk", "eur-exchange")
    }
}
