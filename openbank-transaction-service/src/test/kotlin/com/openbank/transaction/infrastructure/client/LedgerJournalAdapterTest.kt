// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.client

import com.openbank.transaction.application.port.out.LedgerJournalUnavailableException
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
import java.util.UUID

/** ADR-0392: the record-only journal read; never-posting is RecordOnlyTransactionNeverPostsTest. */
class LedgerJournalAdapterTest {

    private val client = mockk<LedgerRestClient>()
    private val adapter = LedgerJournalAdapter(client)
    private val journalId = UUID.randomUUID()

    @Test
    fun `maps the journal`(): Unit = runBlocking {
        val pocket = UUID.randomUUID()
        every { client.getJournal(journalId) } returns Uni.createFrom().item(
            JournalEntryView(
                id = journalId,
                transactionId = journalId,
                status = "POSTED",
                entryDate = "2026-11-30",
                valueDate = "2026-11-30",
                synthetic = false,
                lines = listOf(JournalLineView(pocket, "CREDIT", BigDecimal("1.00"), "CZK")),
            ),
        )
        val view = adapter.findJournal(journalId)!!
        assertThat(view.lines.single().subAccountId).isEqualTo(pocket)
    }

    @Test
    fun `404 is absence, 5xx is unavailable`() {
        every { client.getJournal(journalId) } returns
            Uni.createFrom().failure(WebApplicationException(Response.status(404).build()))
        assertThat(runBlocking { adapter.findJournal(journalId) }).isNull()

        every { client.getJournal(journalId) } returns
            Uni.createFrom().failure(WebApplicationException(Response.status(503).build()))
        assertThatThrownBy { runBlocking { adapter.findJournal(journalId) } }
            .isInstanceOf(LedgerJournalUnavailableException::class.java)

        every { client.getJournal(journalId) } returns Uni.createFrom().failure(java.net.ConnectException("refused"))
        assertThatThrownBy { runBlocking { adapter.findJournal(journalId) } }
            .isInstanceOf(LedgerJournalUnavailableException::class.java)
    }
}
