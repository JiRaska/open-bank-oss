// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.clients.transaction.model.TransactionSearchResult
import com.openbank.swift.application.port.out.AccountDebitsUnavailableException
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.ConnectException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** An incomplete list must never read as "no debit" (#15724). */
class AccountDebitAdapterTest {
    private val account = UUID.randomUUID()
    private val since = Instant.parse("2026-05-27T10:00:00Z")
    private val offsets = mutableListOf<Int>()
    private var answer: (Int) -> Uni<Response> = { ok(emptyList()) }
    private val client = mockk<TransactionServiceClient>().also {
        every {
            it.searchTransactions(
                account, null, null, null, null, null, null, null, null, null, null, null, PAGE, any(),
            )
        } answers {
            val offset = lastArg<Int>()
            offsets += offset
            answer(offset)
        }
    }
    private val adapter = AccountDebitAdapter(client)

    @Test
    fun `only debits of the account from then on count, and failed ones do not`(): Unit = runBlocking {
        val own = row()
        answer = {
            ok(
                listOf(
                    own,
                    row(status = "REVERSED"),
                    row(status = "FAILED"),
                    row(source = UUID.randomUUID()),
                    row(at = since.minusSeconds(1)),
                ),
            )
        }
        val found = adapter.debitsSince(account, since)
        assertThat(found).hasSize(2)
        assertThat(found.first().transactionId).isEqualTo(own.id)
        assertThat(found.first().texts).containsExactly("text", "ref")
    }

    @Test
    fun `it reads on until a page is short or reaches an older transaction`(): Unit = runBlocking {
        answer = { offset -> ok(List(if (offset == 0) PAGE else 1) { row() }) }
        assertThat(adapter.debitsSince(account, since)).hasSize(PAGE + 1)
        assertThat(offsets).containsExactly(0, PAGE)

        offsets.clear()
        answer = { ok(List(PAGE - 1) { row() } + row(at = since.minusSeconds(1))) }
        assertThat(adapter.debitsSince(account, since)).hasSize(PAGE - 1)
        assertThat(offsets).containsExactly(0)
    }

    @Test
    fun `anything but a complete list is an error`() {
        val unusable = listOf<(Int) -> Uni<Response>>(
            { Uni.createFrom().failure(WebApplicationException(Response.status(403).build())) },
            { Uni.createFrom().failure(WebApplicationException(Response.status(503).build())) },
            { Uni.createFrom().failure(ConnectException("refused")) },
            { Uni.createFrom().item(Response.noContent().build()) },
            // Every page is full and nothing is older: the search ends without an answer.
            { ok(List(PAGE) { row() }) },
        )
        unusable.forEach { broken ->
            answer = broken
            assertThatThrownBy { runBlocking { adapter.debitsSince(account, since) } }
                .isInstanceOf(AccountDebitsUnavailableException::class.java)
        }
    }

    private fun row(status: String = "COMPLETED", source: UUID = account, at: Instant = since) = TransactionResponse(
        id = UUID.randomUUID(),
        status = status,
        sourceAccountId = source,
        amount = BigDecimal("10.00"),
        description = "text",
        referenceNumber = "ref",
        initiatedAt = at.atOffset(ZoneOffset.UTC),
    )

    private fun ok(rows: List<TransactionResponse>): Uni<Response> {
        val response = mockk<Response>(relaxed = true)
        every { response.status } returns 200
        every { response.hasEntity() } returns true
        every { response.readEntity(TransactionSearchResult::class.java) } returns
            TransactionSearchResult(`data` = rows)
        return Uni.createFrom().item(response)
    }

    private companion object {
        const val PAGE = 200
    }
}
