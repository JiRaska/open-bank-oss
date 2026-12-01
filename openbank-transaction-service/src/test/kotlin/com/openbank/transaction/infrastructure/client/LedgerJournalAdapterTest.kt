// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.client

import com.openbank.transaction.application.port.out.LedgerJournalUnavailableException
import com.openbank.transaction.application.usecase.RecordOnlyTransactionService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

/** ADR-0392: the record-only path reads one journal and never posts one. */
class LedgerJournalAdapterTest {

    private val client = mockk<LedgerRestClient>()
    private val adapter = LedgerJournalAdapter(client)
    private val journalId = UUID.randomUUID()

    @Test
    fun `maps the journal and makes zero journal POSTs`(): Unit = runBlocking {
        val pocket = UUID.randomUUID()
        every { client.getJournal(journalId) } returns Uni.createFrom().item(
            JournalEntryView(
                id = journalId, transactionId = journalId, status = "POSTED", entryDate = "2026-11-30",
                valueDate = "2026-11-30",
                lines = listOf(JournalLineView(pocket, "CREDIT", BigDecimal("1.00"), "CZK")),
            ),
        )
        val view = adapter.findJournal(journalId)!!
        assertThat(view.lines.single().subAccountId).isEqualTo(pocket)
        verify(exactly = 0) { client.postJournal(any()) }
        verify(exactly = 0) { client.postSyntheticJournal(any(), any()) }
        verify(exactly = 0) { client.reverseJournal(any(), any()) }
    }

    @Test
    fun `404 is absence, 5xx is unavailable`() {
        every { client.getJournal(journalId) } returns Uni.createFrom().failure(WebApplicationException(Response.status(404).build()))
        assertThat(runBlocking { adapter.findJournal(journalId) }).isNull()

        every { client.getJournal(journalId) } returns Uni.createFrom().failure(WebApplicationException(Response.status(503).build()))
        assertThatThrownBy { runBlocking { adapter.findJournal(journalId) } }
            .isInstanceOf(LedgerJournalUnavailableException::class.java)

        every { client.getJournal(journalId) } returns Uni.createFrom().failure(java.net.ConnectException("refused"))
        assertThatThrownBy { runBlocking { adapter.findJournal(journalId) } }
            .isInstanceOf(LedgerJournalUnavailableException::class.java)
    }

    @Test
    fun `the record-only use case has no dependency that can post or start a payment workflow`() {
        val forbidden = setOf(
            LedgerRestClient::class.java,
            LedgerCallGuard::class.java,
            io.temporal.client.WorkflowClient::class.java,
            jakarta.inject.Provider::class.java,
        )
        RecordOnlyTransactionService::class.java.declaredConstructors.forEach { ctor ->
            ctor.parameterTypes.forEach { type ->
                assertThat(forbidden).describedAs("constructor parameter %s", type).doesNotContain(type)
            }
        }
    }
}
