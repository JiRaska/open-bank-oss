// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache-2.0 license.
package com.openbank.interest.infrastructure.client

import com.openbank.interest.application.port.out.CapitalizationPosting
import com.openbank.interest.application.port.out.CapitalizationReceipt
import com.openbank.interest.application.port.out.LedgerPostingRejectedException
import com.openbank.libs.domain.money.Money
import com.openbank.libs.synthetic.SyntheticTaint
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.core.MultivaluedHashMap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate
import java.util.UUID

class CapitalizationReceiptTest {
    private val guard = mockk<LedgerCallGuard>()
    private val config = mockk<InterestLedgerConfig>()
    private val gl = mockk<InterestLedgerConfig.Gl>()
    private val accountId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val journalId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val posting = CapitalizationPosting(
        accountId,
        accountId.toString(),
        LocalDate.of(2026, 10, 1),
        Money(BigDecimal("10"), com.openbank.libs.domain.money.CurrencyCode.of("EUR")),
        Money(BigDecimal.ZERO, com.openbank.libs.domain.money.CurrencyCode.of("EUR")),
        Money(BigDecimal("10"), com.openbank.libs.domain.money.CurrencyCode.of("EUR")),
    )

    private fun adapter(callGuard: LedgerCallGuard = guard): RestLedgerPostingAdapter {
        every { config.gl() } returns gl
        every { config.systemActorId() } returns accountId
        every { gl.interestExpenseEur() } returns accountId
        every { gl.withholdingTaxPayable() } returns accountId
        return RestLedgerPostingAdapter(callGuard, config)
    }

    @Test
    fun confirmedReceiptPreservesActualJournalWithoutSecondPost() {
        every { guard.postJournal(any(), true) } answers {
            val request = firstArg<PostJournalRequest>()
            Uni.createFrom().item(JournalResponse(journalId, request.transactionId, "POSTED", synthetic = true))
        }
        val receipt = adapter().postWithReceipt(posting.copy(synthetic = true)).await().indefinitely()
        assertEquals(CapitalizationReceipt(journalId, true), receipt)
        verify(exactly = 1) { guard.postJournal(any(), true) }
    }

    @Test
    fun syntheticRefusalNeverFallsBackToOrdinaryPosting() {
        val client = mockk<LedgerRestClient>()
        every { client.postSyntheticJournal(any(), SyntheticTaint.headerValue()) } returns Uni.createFrom().failure(
            WebApplicationException(403),
        )
        val adapter = adapter(LedgerCallGuard(client))
        assertThrows(LedgerPostingRejectedException::class.java) {
            adapter.postWithReceipt(posting.copy(synthetic = true)).await().indefinitely()
        }
        verify(exactly = 1) { client.postSyntheticJournal(any(), SyntheticTaint.headerValue()) }
        verify(exactly = 0) { client.postJournal(any()) }
    }

    @Test
    fun ordinaryPostingRemovesAnAmbientSyntheticMarker() {
        val headers = MultivaluedHashMap<String, Any>()
        headers.putSingle(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.headerValue())
        val context = mockk<ClientRequestContext>()
        every { context.uri } returns URI.create("http://127.0.0.1/api/v1/journals")
        every { context.headers } returns headers

        OrdinaryCapitalizationTaintFilter().filter(context)

        assertEquals(null, headers.getFirst(SyntheticTaint.KAFKA_HEADER))
    }

    @Test
    fun unrelatedReceiptCannotBindCapitalization() {
        every { guard.postJournal(any()) } returns
            Uni.createFrom().item(JournalResponse(journalId, accountId, "POSTED", synthetic = false))
        assertThrows(IllegalStateException::class.java) { adapter().postWithReceipt(posting).await().indefinitely() }
    }

    @Test
    fun receiptWithoutClassificationCannotPretendOrdinary() {
        every { guard.postJournal(any()) } answers {
            val request = firstArg<PostJournalRequest>()
            Uni.createFrom().item(JournalResponse(journalId, request.transactionId, "POSTED", synthetic = null))
        }
        assertThrows(IllegalStateException::class.java) { adapter().postWithReceipt(posting).await().indefinitely() }
    }

    @Test
    fun reversedReceiptCannotPretendPosted() {
        every { guard.postJournal(any()) } answers {
            val request = firstArg<PostJournalRequest>()
            Uni.createFrom().item(JournalResponse(journalId, request.transactionId, "REVERSED", synthetic = false))
        }
        assertThrows(IllegalStateException::class.java) { adapter().postWithReceipt(posting).await().indefinitely() }
    }
}
