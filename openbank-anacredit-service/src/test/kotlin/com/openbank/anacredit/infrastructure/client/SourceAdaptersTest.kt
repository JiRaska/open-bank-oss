// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.infrastructure.client

import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.libs.domain.error.DomainException
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.error.UpstreamFailure
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

class SourceAdaptersTest {
    private val date = LocalDate.parse("2026-11-30")

    private fun entry(stage: String?) = LoanBookEntryResponse(
        loanId = UUID.randomUUID(),
        counterpartyRef = UUID.randomUUID(),
        currency = "CZK",
        outstandingPrincipal = BigDecimal("300.00"),
        disbursedOn = LocalDate.parse("2026-01-15"),
        maturityDate = LocalDate.parse("2026-12-30"),
        remainingInstallments = listOf("2026-10-30", "2026-11-29", "2026-11-30", "2026-12-30").map {
            RemainingInstallmentResponse(LocalDate.parse(it), BigDecimal("75.00"), BigDecimal("1.50"))
        },
        assessmentAtAsOf = stage?.let(::RecordedAssessmentResponse),
    )

    @Test
    fun `arrears are the principal and interest due before the date, not on it`() {
        assertThat(
            LendingLoanBookAdapter.toPosition(entry("STAGE_1"), date).arrearsAmount,
        ).isEqualByComparingTo("153.00")
    }

    @Test
    fun `only stage 3 of that day is a default, and no assessment is unknown`() {
        val defaulted = listOf("STAGE_1", "STAGE_2", "STAGE_3", null)
            .map { LendingLoanBookAdapter.toPosition(entry(it), date).defaulted }

        assertThat(defaulted).containsExactly(false, false, true, null)
        assertThrows<UpstreamFailure> { LendingLoanBookAdapter.toPosition(entry("STAGE_4"), date) }
    }

    @Test
    fun `a loan paid out on the date itself is not in default, whatever lending had assessed by then`() {
        val sameDay = entry(null).copy(disbursedOn = date)

        assertThat(LendingLoanBookAdapter.toPosition(sameDay, date).defaulted).isFalse()
        val dayBefore = sameDay.copy(disbursedOn = date.minusDays(1))
        assertThat(LendingLoanBookAdapter.toPosition(dayBefore, date).defaulted).isNull()
    }

    @Test
    fun `a loan without a schedule has an unknown position, not a zero one`() {
        val noSchedule = entry("STAGE_1").copy(
            outstandingPrincipal = BigDecimal("0.00"),
            maturityDate = null,
            remainingInstallments = emptyList(),
        )

        val position = LendingLoanBookAdapter.toPosition(noSchedule, date)

        assertThat(listOf(position.outstandingPrincipal, position.arrearsAmount)).containsOnlyNulls()
    }

    @Test
    fun `a book of another date is refused`(): Unit = runBlocking {
        val adapter =
            LendingLoanBookAdapter(
                lending {
                    Uni.createFrom().item(LoanBookResponse(date.minusDays(1), emptyList()))
                },
                true,
            )

        assertThrows<UpstreamFailure> { adapter.loanBook(date) }
    }

    @Test
    fun `a failed read is the source's failure, never an empty book`(): Unit = runBlocking {
        suspend fun failure(error: Throwable): DomainException =
            assertThrows { LendingLoanBookAdapter(lending { Uni.createFrom().failure(error) }, true).loanBook(date) }

        assertThat(failure(WebApplicationException(403))).isInstanceOf(UpstreamFailure::class.java)
        assertThat(failure(WebApplicationException(404))).isInstanceOf(UpstreamFailure::class.java)
        assertThat(failure(ProcessingException("timeout"))).isInstanceOf(Unavailable::class.java)
    }

    @Test
    fun `companies and trusts are legal entities, people and sole traders are not`() {
        val types = listOf("COMPANY", "TRUST", "INDIVIDUAL", "SOLE_TRADER", "SOMETHING_NEW")
            .map(PartyTypeAdapter::toCounterpartyType)

        assertThat(types).containsExactly(
            CounterpartyType.LEGAL_ENTITY,
            CounterpartyType.LEGAL_ENTITY,
            CounterpartyType.NATURAL_PERSON,
            CounterpartyType.NATURAL_PERSON,
            null,
        )
    }

    @Test
    fun `a party nobody holds has no type, and a refused read is a failure`(): Unit = runBlocking {
        fun party(status: Int) = PartyTypeAdapter(
            object : PartyTypeRestClient {
                override fun getParty(id: UUID): Uni<PartyTypeResponse> =
                    Uni.createFrom().failure(WebApplicationException(status))
            },
        )

        assertThat(party(404).typeOf(UUID.randomUUID())).isNull()
        assertThrows<UpstreamFailure> { party(403).typeOf(UUID.randomUUID()) }
    }

    @Test
    fun `CZK and other currencies are converted through the CZK fixing`(): Unit = runBlocking {
        val rates = Fixings("EUR" to "25.00", "USD" to "20.00")
        val adapter = CnbEurRateAdapter(rates)

        assertThat(adapter.eurPerUnit("EUR", date)).isEqualByComparingTo("1")
        assertThat(adapter.eurPerUnit("CZK", date)).isEqualByComparingTo("0.04")
        assertThat(adapter.eurPerUnit("USD", date)).isEqualByComparingTo("0.8")
        assertThat(adapter.eurPerUnit("JPY", date)).isNull()
    }

    @Test
    fun `a month that ends on a holiday uses the last working day's fixing`(): Unit = runBlocking {
        val rates = Fixings("EUR" to "25.00")

        // Easter Sunday; 29 March was Good Friday.
        CnbEurRateAdapter(rates).eurPerUnit("CZK", LocalDate.parse("2024-03-31"))

        assertThat(rates.askedFor).containsExactly("2024-03-28")
    }

    @Test
    fun `an older fixing that is still valid is not that day's fixing`(): Unit = runBlocking {
        assertThat(CnbEurRateAdapter(Fixings("EUR" to "25.00", daysOld = 1)).eurPerUnit("CZK", date)).isNull()
    }

    @Test
    fun `a fixing of zero is refused`(): Unit = runBlocking {
        assertThrows<UpstreamFailure> { CnbEurRateAdapter(Fixings("EUR" to "0")).eurPerUnit("CZK", date) }
    }

    private fun lending(answer: () -> Uni<LoanBookResponse>) = object : LendingLoanBookRestClient {
        override fun loanBook(asOf: String) = answer()
    }

    private class Fixings(vararg rates: Pair<String, String>, private val daysOld: Long = 0) : CnbRateRestClient {
        private val rates = rates.toMap()
        val askedFor = mutableListOf<String>()

        override fun rate(base: String, quote: String, source: String, asOf: String): Uni<CnbRateResponse> {
            askedFor += asOf
            val rate = rates[base] ?: return Uni.createFrom().failure(WebApplicationException(404))
            val day = LocalDate.parse(asOf).minusDays(daysOld)
            val from = day.atStartOfDay(java.time.ZoneId.of("Europe/Prague")).toInstant()
            return Uni.createFrom().item(CnbRateResponse(BigDecimal(rate), from))
        }
    }
}
