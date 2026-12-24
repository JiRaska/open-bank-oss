// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.adapter

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.lending.application.port.out.LedgerPostResult
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerReceipt
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.infrastructure.client.JournalLineResponse
import com.openbank.lending.infrastructure.client.JournalResponse
import com.openbank.lending.infrastructure.client.LedgerCallGuard
import com.openbank.lending.infrastructure.client.LendingGlChart
import com.openbank.lending.infrastructure.client.LendingLedgerConfig
import com.openbank.lending.infrastructure.client.PostJournalRequest
import com.openbank.libs.api.error.NulByteObjectMapperCustomizer
import com.openbank.libs.domain.money.Money
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.SoftAssertions
import org.jboss.resteasy.reactive.RestResponse
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * The REST ledger adapter must hand the guard a balanced journal built from the configured GL chart,
 * dated by the injected clock — and surface (not swallow) a ledger failure so the posting Uni fails
 * the surrounding business operation.
 */
class RestLedgerPostingAdapterTest {

    private val guard = mockk<LedgerCallGuard>()
    private val config = mockk<LendingLedgerConfig>()
    private val clock = Clock.fixed(Instant.parse("2026-05-30T12:00:00Z"), ZoneOffset.UTC)

    // The posting fixture is EUR (Money.of("12000.00","EUR")), so the adapter must select the EUR
    // GL account set from LendingGlChart — the multi-currency correctness this guards (issue #1275).
    private val eurAccounts = LendingGlChart.accountsFor("EUR")
    private val actor = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
    private val partyId = UUID.fromString("55555555-5555-5555-5555-555555555555")

    private val adapter = RestLedgerPostingAdapter(guard, config, clock)

    private fun posting(kind: PostingKind = PostingKind.DISBURSEMENT) = LedgerPosting(
        reference = "loan:42:disbursement",
        partyId = partyId,
        amount = Money.of("12000.00", "EUR"),
        kind = kind,
    )

    @Test
    fun `persisted accrual replays exact body and requires the provider POSTED dated receipt`() {
        adapter.objectMapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        every { config.systemActorId() } returns actor
        val proposal = posting(
            PostingKind.INTEREST_ACCRUAL,
        ).copy(accountingDate = java.time.LocalDate.parse("2026-05-30"))
        val stored = adapter.prepareAccrual(proposal)
        val requests = mutableListOf<PostJournalRequest>()
        val journal = UUID.randomUUID()
        every { guard.postJournal(capture(requests)) } returns Uni.createFrom().item(
            JournalResponse(journal, stored.transactionId, "POSTED", "2026-05-30"),
        )
        val first = adapter.postPreparedAccrual(stored).await().indefinitely()
        val second = adapter.postPreparedAccrual(stored).await().indefinitely()
        assertThat(first).isEqualTo(second)
        assertThat(requests).hasSize(2)
        assertThat(requests[0]).isEqualTo(requests[1])
        assertThat(adapter.objectMapper.writeValueAsString(requests[0])).isEqualTo(stored.requestJson)
        assertThat(stored.requestJson).doesNotContain("branchBookId")
        for (invalid in listOf(
            JournalResponse(journal, stored.transactionId, "POSTED"),
            JournalResponse(journal, stored.transactionId, "PENDING", "2026-05-30"),
            JournalResponse(journal, UUID.randomUUID(), "POSTED", "2026-05-30"),
            JournalResponse(journal, stored.transactionId, "POSTED", "2026-05-31"),
            JournalResponse(UUID(0, 0), stored.transactionId, "POSTED", "2026-05-30"),
        )) {
            every { guard.postJournal(any()) } returns Uni.createFrom().item(invalid)
            assertThatThrownBy { adapter.postPreparedAccrual(stored).await().indefinitely() }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy {
            adapter.postPreparedAccrual(
                stored.copy(
                    requestJson =
                    stored.requestJson.replace("12000.00", "12001.00") + " ",
                ),
            )
        }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a re-dated accrual changes only its entry date and accepts a journal booked for the earlier day`() {
        adapter.objectMapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        every { config.systemActorId() } returns actor
        val first = java.time.LocalDate.parse("2026-05-30")
        val stored = adapter.prepareAccrual(posting(PostingKind.INTEREST_ACCRUAL).copy(accountingDate = first))

        val moved = adapter.redateAccrual(adapter.redateAccrual(stored, first.plusDays(1)), first.plusDays(2))

        assertThat(moved.requestJson)
            .isEqualTo(stored.requestJson.replace("\"entryDate\":\"2026-05-30\"", "\"entryDate\":\"2026-06-01\""))
        assertThat(moved.requestJson).contains("\"valueDate\":\"2026-05-30\"")
        assertThat(moved).isEqualTo(
            stored.copy(accountingDate = first.plusDays(2), requestJson = moved.requestJson),
        )
        fun answer(day: String) {
            every { guard.postJournal(any()) } returns Uni.createFrom().item(
                JournalResponse(UUID.randomUUID(), stored.transactionId, "POSTED", day),
            )
        }
        for (day in listOf("2026-05-30", "2026-06-01")) {
            answer(day)
            assertThat(adapter.postPreparedAccrual(moved).await().indefinitely().accountingDate).isEqualTo(day)
        }
        for (day in listOf("2026-05-29", "2026-06-02")) {
            answer(day)
            assertThatThrownBy { adapter.postPreparedAccrual(moved).await().indefinitely() }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `posts a clock-dated journal built from the loan-currency GL accounts`() {
        val requestSlot: CapturingSlot<PostJournalRequest> = slot()
        every { config.systemActorId() } returns actor
        every { guard.postJournal(capture(requestSlot)) } returns Uni.createFrom().item(
            JournalResponse(id = UUID.randomUUID(), transactionId = UUID.randomUUID(), status = "POSTED"),
        )

        val result = adapter.post(posting()).await().indefinitely()

        assertThat(result).isEqualTo(Unit)
        val request = requestSlot.captured
        assertThat(request.idempotencyKey).isEqualTo("loan:42:disbursement")
        assertThat(request.entryDate).isEqualTo("2026-05-30")
        assertThat(request.valueDate).isEqualTo("2026-05-30")
        assertThat(request.createdBy).isEqualTo(actor)
        assertThat(request.lines).hasSize(2)
        // EUR posting → EUR loans-receivable (DEBIT) / EUR funding-clearing (CREDIT), NOT the CZK leaves.
        assertThat(request.lines.map { it.glAccountId })
            .containsExactly(eurAccounts.loansReceivable, eurAccounts.fundingClearing)
        assertThat(request.lines.map { it.currencyCode }).containsOnly("EUR")
        verify(exactly = 1) { guard.postJournal(any()) }
    }

    @Test
    fun `branch disbursement requires a receipt for the same book`() {
        val book = UUID.randomUUID()
        val journal = UUID.randomUUID()
        val submitted = slot<PostJournalRequest>()
        every { config.systemActorId() } returns actor
        every { guard.postJournal(capture(submitted)) } answers {
            Uni.createFrom().item(JournalResponse(journal, submitted.captured.transactionId, "POSTED"))
        }

        assertThatThrownBy {
            adapter.postConfirmedDisbursement(posting().copy(branchBookId = book)).await().indefinitely()
        }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(submitted.captured.branchBookId).isEqualTo(book)

        every { guard.postJournal(capture(submitted)) } answers {
            val request = submitted.captured
            Uni.createFrom().item(JournalResponse(journal, request.transactionId, "POSTED", branchBookId = book))
        }
        assertThat(adapter.postConfirmedDisbursement(posting().copy(branchBookId = book)).await().indefinitely())
            .isEqualTo(Unit)
    }

    @Test
    fun `a ledger failure propagates instead of being swallowed`() {
        every { config.systemActorId() } returns actor
        every { guard.postJournal(any()) } returns Uni.createFrom().failure(IllegalStateException("ledger down"))

        assertThatThrownBy { adapter.post(posting(PostingKind.WRITE_OFF)).await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("ledger down")
    }

    // #10904: the header is the only thing telling a replay from a posting. An absent header (a
    // ledger older than API 1.20.0) must read as UNCONFIRMED, never as POSTED.
    @Test
    fun `the Idempotent-Replayed header decides POSTED, REPLAYED or UNCONFIRMED`() {
        every { config.systemActorId() } returns actor
        val body = JournalResponse(id = UUID.randomUUID(), transactionId = UUID.randomUUID(), status = "POSTED")
        fun answer(header: String?): LedgerPostResult {
            val builder = RestResponse.ResponseBuilder.create(RestResponse.Status.CREATED, body)
            header?.let { builder.header("Idempotent-Replayed", it) }
            every { guard.postJournalWithHeaders(any()) } returns Uni.createFrom().item(builder.build())
            return adapter.postReportingReplay(posting()).await().indefinitely()
        }

        assertThat(answer("false")).isEqualTo(LedgerPostResult.POSTED)
        assertThat(answer("true")).isEqualTo(LedgerPostResult.REPLAYED)
        assertThat(answer(null)).isEqualTo(LedgerPostResult.UNCONFIRMED)
    }

    // With the fleet's own String deserializer; LoanExitIT repeats it with the service's injected mapper.
    @Test
    fun `an amount sent as a number is read as the booked amount`() {
        val mapper = jacksonObjectMapper().also { NulByteObjectMapperCustomizer().customize(it) }

        val receipt = LedgerAnswers.adapter(LedgerAnswers.READABLE, clock, mapper)
            .postForReceipt(posting()).await().indefinitely()

        assertThat(receipt).isEqualTo(LedgerReceipt(LedgerPostResult.REPLAYED, Money.of("11900.00", "EUR")))
    }

    @Test
    fun `lines that cannot be read fail no posting that the ledger has booked`() {
        val softly = SoftAssertions()
        LedgerAnswers.unreadable.forEach { (case, lines) ->
            val real = LedgerAnswers.adapter(lines, clock)
            val accrual = posting(PostingKind.INTEREST_ACCRUAL)
                .copy(accountingDate = java.time.LocalDate.parse("2026-05-30"))

            mapOf<String, () -> Any?>(
                "repayment" to { real.post(posting(PostingKind.PRINCIPAL_REPAYMENT)).await().indefinitely() },
                "disbursement" to { real.postConfirmedDisbursement(posting()).await().indefinitely() },
                "accrual" to { real.postPreparedAccrual(real.prepareAccrual(accrual)).await().indefinitely() },
                "backfill" to { real.postReportingReplay(posting()).await().indefinitely() },
                "exit" to {
                    val receipt = real.postForReceipt(posting()).await().indefinitely()
                    assertThat(receipt).isEqualTo(LedgerReceipt(LedgerPostResult.REPLAYED, null))
                },
            ).forEach { (caller, post) ->
                softly.assertThatCode { post() }.describedAs("[$case/$caller]").doesNotThrowAnyException()
            }
        }
        softly.assertAll()
    }

    @Test
    fun `the receipt carries the amount of the stored journal, not the requested one`() {
        every { config.systemActorId() } returns actor
        fun receipt(lines: List<JournalLineResponse>?): LedgerReceipt {
            val body = JournalResponse(UUID.randomUUID(), UUID.randomUUID(), "POSTED", lines = lines)
            every { guard.postJournalWithHeaders(any()) } returns Uni.createFrom().item(
                RestResponse.ResponseBuilder.create(RestResponse.Status.CREATED, body)
                    .header("Idempotent-Replayed", "true").build(),
            )
            return adapter.postForReceipt(posting()).await().indefinitely()
        }

        val stored = listOf(
            JournalLineResponse("DEBIT", "11900.0000", "EUR"),
            JournalLineResponse("CREDIT", "11900.0000", "EUR"),
        )

        assertThat(receipt(stored).result).isEqualTo(LedgerPostResult.REPLAYED)
        assertThat(receipt(stored).booked?.amount).isEqualByComparingTo("11900.00")
        assertThat(receipt(null).booked).isNull()
    }
}
