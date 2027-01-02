// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.application

import com.openbank.anacredit.application.port.out.DebtorTypePort
import com.openbank.anacredit.application.port.out.EurRatePort
import com.openbank.anacredit.application.port.out.LoanBookPort
import com.openbank.anacredit.application.port.out.LoanBookPosition
import com.openbank.anacredit.application.port.out.LoanExposureCaptureRepository
import com.openbank.anacredit.application.port.out.LoanLifecyclePort
import com.openbank.anacredit.domain.model.CounterpartyType
import com.openbank.anacredit.domain.model.LoanExposureCapture
import com.openbank.anacredit.domain.model.LoanExposureGap
import com.openbank.anacredit.domain.model.LoanLifecycle
import com.openbank.anacredit.infrastructure.observability.AnaCreditMetricsAdapter
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.ValidationFailure
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class LoanExposureCaptureServiceTest {
    private val november = LocalDate.parse("2026-11-30")
    private val company = UUID.randomUUID()
    private val person = UUID.randomUUID()

    private val sources = Sources()
    private val stored = Store()
    private val registry = SimpleMeterRegistry()

    private fun service(now: String = "2026-12-01T08:30:00Z") = LoanExposureCaptureService(
        sources,
        sources,
        LoanCaptureRecheck(sources, sources),
        sources,
        sources,
        stored,
        AnaCreditMetricsAdapter(registry),
        Clock.fixed(Instant.parse(now), ZoneOffset.UTC),
    )

    private fun position(debtor: UUID = company, currency: String = "CZK", defaulted: Boolean? = false) =
        LoanBookPosition(
            loanId = UUID.randomUUID(),
            debtorId = debtor,
            currency = currency,
            outstandingPrincipal = BigDecimal("1000000.00"),
            arrearsAmount = BigDecimal.ZERO,
            disbursedOn = LocalDate.parse("2026-01-15"),
            defaulted = defaulted,
        )

    private fun captures(outcome: String) = registry.find("openbank.anacredit.loan_book.captures")
        .tag("outcome", outcome).counter()?.count() ?: 0.0

    @Test
    fun `the book of the month end is captured with the debtor type and the EUR commitment`(): Unit = runBlocking {
        sources.book = listOf(position(), position(debtor = person))

        val result = service().capture(november)

        assertThat(result.created).isTrue()
        assertThat(result.capture.complete).isTrue()
        assertThat(result.capture.loanBookCount).isEqualTo(2)
        assertThat(
            result.capture.exposures.single {
                it.debtorId == company
            }.commitmentEur,
        ).isEqualByComparingTo("40000.00")
        val household = result.capture.exposures.single { it.debtorId == person }
        assertThat(listOf(household.outstandingPrincipal, household.arrearsAmount, household.defaulted))
            .containsOnlyNulls()
        assertThat(sources.askedFor).containsExactly(november)
        assertThat(captures("complete")).isEqualTo(1.0)
    }

    @Test
    fun `a complete month is never captured again`(): Unit = runBlocking {
        sources.book = listOf(position())
        val first = service().capture(november).capture
        sources.book = emptyList()

        val second = service("2027-02-05T08:30:00Z").capture(november)

        assertThat(second.created).isFalse()
        assertThat(second.capture).isEqualTo(first)
        assertThat(sources.askedFor).hasSize(1)
    }

    @Test
    fun `an incomplete month is captured again once the value exists`(): Unit = runBlocking {
        val loan = position(defaulted = null)
        sources.book = listOf(loan)
        val first = service().capture(november).capture
        assertThat(first.complete).isFalse()
        assertThat(first.exposures.single().gaps).containsExactly(LoanExposureGap.DEFAULT_STATUS)

        sources.book = listOf(loan.copy(defaulted = true))

        val second = service().capture(november)
        assertThat(second.created).isTrue()
        assertThat(second.capture.complete).isTrue()
        assertThat(captures("incomplete")).isEqualTo(1.0)
    }

    @Test
    fun `a loan the facts prove open but the book no longer has is unresolved`(): Unit = runBlocking {
        val closedSince = UUID.randomUUID()
        val onBook = position()
        sources.book = listOf(onBook)
        sources.lifecycle = listOf(
            LoanLifecycle(closedSince, company, "CZK", openAtDate = true),
            LoanLifecycle(onBook.loanId, company, "CZK", openAtDate = true),
        )

        val capture = service().capture(november).capture

        assertThat(capture.complete).isFalse()
        assertThat(capture.exposures).hasSize(2)
        assertThat(capture.exposures.single { it.loanId == closedSince }.gaps)
            .containsExactly(LoanExposureGap.LOAN_BOOK_POSITION)
    }

    @Test
    fun `a household loan that left the book does not hold the month open`(): Unit = runBlocking {
        sources.lifecycle = listOf(LoanLifecycle(UUID.randomUUID(), person, "CZK", openAtDate = true))

        assertThat(service().capture(november).capture.complete).isTrue()
    }

    @Test
    fun `a loan that had ended is not expected, and is a conflict when the book still has it`(): Unit = runBlocking {
        val onBook = position()
        sources.book = listOf(onBook)
        sources.lifecycle = listOf(
            LoanLifecycle(onBook.loanId, company, "CZK", openAtDate = false),
            LoanLifecycle(UUID.randomUUID(), company, "CZK", openAtDate = false),
        )

        val exposure = service().capture(november).capture.exposures.single()

        assertThat(exposure.gaps).containsExactly(LoanExposureGap.LIFECYCLE_CONFLICT)
    }

    @Test
    fun `an unknown debtor and a missing rate stay unknown`(): Unit = runBlocking {
        val unknown = position(debtor = UUID.randomUUID())
        val noRate = position(currency = "USD")
        sources.book = listOf(unknown, noRate)

        val gaps = service().capture(november).capture.exposures.associate { it.loanId to it.gaps }

        assertThat(gaps[unknown.loanId]).containsExactly(LoanExposureGap.DEBTOR_TYPE)
        assertThat(gaps[noRate.loanId]).containsExactly(LoanExposureGap.COMMITMENT_EUR)
    }

    @Test
    fun `a row the store dropped makes the month incomplete`(): Unit = runBlocking {
        sources.book = listOf(position(), position())
        stored.dropFirstRow = true

        val capture = service().capture(november).capture

        assertThat(capture.complete).isFalse()
        assertThat(capture.capturedFromBook).isEqualTo(1)
        assertThat(captures("incomplete")).isEqualTo(1.0)
    }

    @Test
    fun `only the last day of a month that has ended can be captured`(): Unit = runBlocking {
        for (date in listOf("2026-11-29", "2026-12-31", "2027-01-31")) {
            assertThrows<ValidationFailure>(date) { service().capture(LocalDate.parse(date)) }
        }
        // Already December in Prague, but lending's 30 November ends at midnight UTC.
        assertThrows<ValidationFailure> { service("2026-11-30T23:59:59Z").capture(november) }
        assertThat(service("2026-12-01T00:00:00Z").capture(november).created).isTrue()
    }

    @Test
    fun `a loan rescheduled before the capture is unresolved, one rescheduled after it is not`(): Unit = runBlocking {
        val loan = position()
        sources.book = listOf(loan)
        fun rescheduledAt(at: String) {
            sources.lifecycle = listOf(LoanLifecycle(loan.loanId, company, "CZK", true, Instant.parse(at)))
        }
        rescheduledAt("2026-12-01T08:00:00Z")

        val first = service().capture(november).capture
        assertThat(first.exposures.single().gaps).containsExactly(LoanExposureGap.RESCHEDULED)

        rescheduledAt("2026-12-01T09:00:00Z")
        assertThat(service().capture(november).capture.complete).isTrue()
    }

    @Test
    fun `a fact that arrives after the capture withdraws its completeness`(): Unit = runBlocking {
        sources.book = listOf(position())
        assertThat(service().capture(november).capture.complete).isTrue()
        val missed = UUID.randomUUID()
        sources.lifecycle = listOf(LoanLifecycle(missed, company, "CZK", openAtDate = true))

        val again = service().capture(november)

        assertThat(again.created).isFalse()
        assertThat(again.capture.complete).isFalse()
        assertThat(again.capture.exposures.single { it.gaps.isNotEmpty() }.loanId).isEqualTo(missed)
    }

    @Test
    fun `a late fact about a household leaves the month complete`(): Unit = runBlocking {
        sources.book = listOf(position())
        service().capture(november)
        sources.lifecycle = listOf(LoanLifecycle(UUID.randomUUID(), person, "CZK", openAtDate = true))

        assertThat(service().capture(november).capture.complete).isTrue()
    }

    @Test
    fun `a late fact that a captured loan had ended before the date is a conflict`(): Unit = runBlocking {
        val loan = position()
        sources.book = listOf(loan)
        assertThat(service().capture(november).capture.complete).isTrue()
        sources.lifecycle = listOf(LoanLifecycle(loan.loanId, company, "CZK", openAtDate = false))

        assertThat(service().capture(november).capture.exposures.single().gaps)
            .containsExactly(LoanExposureGap.LIFECYCLE_CONFLICT)
    }

    @Test
    fun `a loan whose position lending cannot state is unresolved, not repaid`(): Unit = runBlocking {
        sources.book = listOf(position().copy(outstandingPrincipal = null, arrearsAmount = null))

        assertThat(service().capture(november).capture.exposures.single().gaps)
            .containsExactly(LoanExposureGap.LOAN_BOOK_POSITION)
    }

    @Test
    fun `a month the facts do not cover is refused`(): Unit = runBlocking {
        sources.completeSince = LocalDate.parse("2026-12-01")
        assertThrows<ValidationFailure> { service().capture(november) }

        sources.completeSince = null
        assertThrows<Conflict> { service().capture(november) }
        assertThat(sources.askedFor).isEmpty()
    }

    @Test
    fun `with the read switched off nothing is captured`(): Unit = runBlocking {
        sources.enabled = false

        assertThrows<Conflict> { service().capture(november) }
        assertThat(stored.captures).isEmpty()
    }

    private inner class Sources :
        LoanBookPort,
        LoanLifecyclePort,
        DebtorTypePort,
        EurRatePort {
        override var enabled = true
        var book: List<LoanBookPosition> = emptyList()
        var lifecycle: List<LoanLifecycle> = emptyList()
        val askedFor = mutableListOf<LocalDate>()

        override suspend fun loanBook(asOf: LocalDate) = book.also { askedFor += asOf }
        override var completeSince: LocalDate? = LocalDate.parse("2026-11-30")
        override suspend fun lifecycleAt(asOf: LocalDate) = lifecycle
        override suspend fun typeOf(partyId: UUID) = when (partyId) {
            company -> CounterpartyType.LEGAL_ENTITY
            person -> CounterpartyType.NATURAL_PERSON
            else -> null
        }

        override suspend fun eurPerUnit(currency: String, asOf: LocalDate) =
            BigDecimal("0.04").takeIf { currency == "CZK" }
    }

    private class Store : LoanExposureCaptureRepository {
        val captures = mutableListOf<LoanExposureCapture>()
        var dropFirstRow = false

        override suspend fun saveUnlessComplete(capture: LoanExposureCapture): Boolean {
            if (findLatest(capture.referenceDate)?.complete == true) return false
            return captures.add(if (dropFirstRow) capture.copy(exposures = capture.exposures.drop(1)) else capture)
        }

        override suspend fun findLatest(referenceDate: LocalDate) =
            captures.lastOrNull { it.referenceDate == referenceDate }
    }
}
