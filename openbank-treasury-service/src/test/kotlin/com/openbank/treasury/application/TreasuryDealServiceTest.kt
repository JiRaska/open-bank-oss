// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.treasury.application.port.`in`.DraftDealCommand
import com.openbank.treasury.application.port.`in`.PositionBasis
import com.openbank.treasury.application.port.out.CounterpartyRepository
import com.openbank.treasury.application.port.out.CurveSetPort
import com.openbank.treasury.application.port.out.DealChangedException
import com.openbank.treasury.application.port.out.DealRepository
import com.openbank.treasury.application.port.out.FxMidRatePort
import com.openbank.treasury.application.port.out.FxRateTolerance
import com.openbank.treasury.application.port.out.UnknownCounterpartyException
import com.openbank.treasury.application.usecase.SimulatedQuoteService
import com.openbank.treasury.application.usecase.TreasuryDealService
import com.openbank.treasury.domain.DealFixtures
import com.openbank.treasury.domain.glCode
import com.openbank.treasury.domain.model.Counterparty
import com.openbank.treasury.domain.model.CounterpartyKind
import com.openbank.treasury.domain.model.CurvePillar
import com.openbank.treasury.domain.model.CurveSetView
import com.openbank.treasury.domain.model.Deal
import com.openbank.treasury.domain.model.DealState
import com.openbank.treasury.domain.model.FxSide
import com.openbank.treasury.domain.model.LimitBreachedException
import com.openbank.treasury.domain.model.MarketCurve
import com.openbank.treasury.domain.model.PostingEvent
import com.openbank.treasury.domain.model.ProductType
import com.openbank.treasury.domain.model.QuoteUnavailableException
import com.openbank.treasury.domain.model.Side
import com.openbank.treasury.infrastructure.LegWireJackson
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@Suppress("LargeClass") // one service, every lifecycle path
class TreasuryDealServiceTest {

    private val monday = DealFixtures.MONDAY
    private var clock: Clock = Clock.fixed(monday.atTime(9, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private val deals = InMemoryDeals()
    private val ledger = RecordingLedger()
    private val cps = object : CounterpartyRepository {
        val all = listOf(
            DealFixtures.bankA,
            Counterparty("CNB", "ČNB", CounterpartyKind.CENTRAL_BANK, mapOf("CZK" to BigDecimal("1E12")), false),
        )
        override suspend fun findById(id: String) = all.find { it.id == id }
        override suspend fun list() = all
    }
    private val mapper = LegWireJackson.register(ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule()))
    private var fxMid: FxMidRatePort = FxMidRatePort.NONE
    private var tolerance: FxRateTolerance = FxRateTolerance.DISABLED
    private var confirmationRequired = true
    private var curveSet: CurveSetView? = null
    private var curvesDown = false
    private val curvePort = CurveSetPort {
        if (curvesDown) throw QuoteUnavailableException("risk engine unreachable") else curveSet
    }
    private var quotes: SimulatedQuoteService? = null
    private val service get() =
        TreasuryDealService(
            deals, cps, ledger, mapper, clock, fxMid, tolerance, confirmationRequired, quotes,
            DealFixtures.permissiveProductLimits,
            lateJournals = { lateCounts.merge(it, 1, Int::plus) },
        )

    private val lateCounts = mutableMapOf<PostingEvent, Int>()

    /** A flat 3.5 % CZEONIA curve: 30-day mid 3.4570 %, SIMBK-A (5 bp) bid 3.4070 / ask 3.5070. */
    private fun quotesOn() {
        curveSet = CurveSetView(
            UUID.fromString("0191c0de-0000-7000-8000-00000000c5e7"),
            monday,
            "synthetic",
            listOf(MarketCurve("CZEONIA", "CZK", listOf(CurvePillar(monday.plusDays(1), BigDecimal("0.035"))))),
        )
        quotes = SimulatedQuoteService(curvePort, cps, mapOf("SIMBK-A" to 5), enabled = true)
    }

    /** Bank buys (or sells) EUR against CZK; value date left to default (T+2). */
    private fun fx(
        eur: String = "10000.00",
        rate: String = "25.000000",
        side: FxSide = FxSide.BUY,
        valueDate: LocalDate? = null,
    ) = DraftDealCommand(
        ProductType.FX_SPOT,
        "SIMBK-A",
        "EUR",
        BigDecimal(eur),
        BigDecimal(rate),
        null,
        valueDate,
        null,
        null,
        fxSide = side,
    )

    private fun cmd(
        principal: String = "100000.00",
        product: ProductType = ProductType.MM_PLACEMENT,
        cp: String = "SIMBK-A",
        maturity: LocalDate? = monday.plusDays(7),
        value: LocalDate = monday,
        currency: String = "CZK",
    ) = DraftDealCommand(product, cp, currency, BigDecimal(principal), BigDecimal("4.00"), null, value, maturity, null)

    private suspend fun book(c: DraftDealCommand = cmd()): Deal {
        val d = service.draft(c, DealFixtures.dealer)
        service.submit(d.id, DealFixtures.dealer)
        return service.approve(d.id, DealFixtures.approver)
    }

    @Test
    fun `approve and reject compare the stored row revision even for unchanged terms`(): Unit = runBlocking {
        val draft = service.draft(cmd(), DealFixtures.dealer)
        val pending = service.submit(draft.id, DealFixtures.dealer).copy(rowVersion = 9L)
        deals.rows[draft.id] = pending
        val checker = DealFixtures.approver
        assertThatThrownBy { runBlocking { service.approve(draft.id, checker, reviewRevision = 8L) } }
            .isInstanceOf(DealChangedException::class.java)
        assertThatThrownBy { runBlocking { service.reject(draft.id, "review", checker, reviewRevision = 8L) } }
            .isInstanceOf(DealChangedException::class.java)
        assertThat(deals.findById(draft.id)).isEqualTo(pending)
        val rejected = service.reject(draft.id, "review", checker, reviewRevision = 9L)
        assertThat(rejected.state).isEqualTo(DealState.DRAFT)
        val submitted = service.submit(draft.id, DealFixtures.dealer)
        deals.rows[draft.id] = submitted.copy(rowVersion = 11L)
        assertThatThrownBy { runBlocking { service.approve(draft.id, checker, reviewRevision = 9L) } }
            .isInstanceOf(DealChangedException::class.java)
        assertThat(service.approve(draft.id, checker, reviewRevision = 11L).state).isEqualTo(DealState.BOOKED)
    }

    @Test
    fun `an unknown counterparty is a bad request`(): Unit = runBlocking {
        assertThatThrownBy { runBlocking { service.draft(cmd(cp = "NOPE"), DealFixtures.dealer) } }
            .isInstanceOf(UnknownCounterpartyException::class.java)
    }

    @Test
    fun `a deal drafted after 22 00 UTC in summer takes the Prague trade date, not UTC's`(): Unit = runBlocking {
        // 22:30 UTC on 15 July is 00:30 CEST on 16 July: the dealer in Prague is already on the 16th.
        assertTradeDateDefaultsToPrague(java.time.Instant.parse("2026-07-15T22:30:00Z"), LocalDate.parse("2026-07-16"))
    }

    @Test
    fun `a deal drafted after 23 00 UTC in winter takes the Prague trade date, not UTC's`(): Unit = runBlocking {
        // 23:30 UTC on 15 January is 00:30 CET on 16 January.
        assertTradeDateDefaultsToPrague(java.time.Instant.parse("2026-01-15T23:30:00Z"), LocalDate.parse("2026-01-16"))
    }

    @Test
    fun `after 22 00 UTC in summer the simulated market settles a deal valued on the Prague day`(): Unit =
        runBlocking { assertSettlesOnPragueDay(java.time.Instant.parse("2026-07-15T22:30:00Z"), "2026-07-16") }

    @Test
    fun `after 23 00 UTC in winter the simulated market settles a deal valued on the Prague day`(): Unit =
        runBlocking { assertSettlesOnPragueDay(java.time.Instant.parse("2026-01-15T23:30:00Z"), "2026-01-16") }

    @Test
    fun `after 22 00 UTC the simulated market matures a deal due on the Prague day`(): Unit = runBlocking {
        val b = bookOnPragueDay(java.time.Instant.parse("2026-07-15T22:30:00Z"), LocalDate.parse("2026-07-16"))
        service.runSimulatedMarket()
        // 22:30 UTC on the 22nd is the 23rd in Prague: the maturity date.
        clock = Clock.fixed(java.time.Instant.parse("2026-07-22T22:30:00Z"), ZoneOffset.UTC)
        service.runSimulatedMarket()
        assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.MATURED)
        assertThat(ledger.entryDates["treasury:${b.id}:matured"]).isEqualTo(LocalDate.parse("2026-07-23"))
    }

    @Test
    fun `a reversal after 22 00 UTC is entered on the Prague day`(): Unit = runBlocking {
        val b = bookOnPragueDay(java.time.Instant.parse("2026-07-15T22:30:00Z"), LocalDate.parse("2026-07-16"))
        service.runSimulatedMarket()
        service.reverse(b.id, "test", DealFixtures.approver)
        assertThat(ledger.entryDates["treasury:${b.id}:reversed"]).isEqualTo(LocalDate.parse("2026-07-16"))
    }

    private suspend fun assertSettlesOnPragueDay(at: java.time.Instant, pragueDay: String) {
        val prague = LocalDate.parse(pragueDay)
        val b = bookOnPragueDay(at, prague)
        // Under the UTC date the value date is still tomorrow and the deal would stay CONFIRMED.
        service.runSimulatedMarket()
        assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.SETTLED)
        assertThat(ledger.entryDates["treasury:${b.id}:settled"]).isEqualTo(prague)
    }

    /**
     * Pins the shape `TreasuryOutboxAtomicityIT` used to get wrong: a value date taken from the UTC
     * wall clock is the PREVIOUS day between 22:00 and 24:00 UTC in summer, so a draft defaulting
     * its trade date to the Prague day rejects it. The bank-zone date is the one callers must send.
     */
    @Test
    fun `a value date taken from the UTC date after 22 00 UTC precedes the Prague trade date`(): Unit = runBlocking {
        clock = Clock.fixed(java.time.Instant.parse("2026-07-22T22:30:00Z"), ZoneOffset.UTC)
        val utcDate = LocalDate.now(clock)
        val bankDate = AccountingClock.bank(clock).today()
        assertThat(utcDate).isEqualTo(LocalDate.parse("2026-07-22"))
        assertThat(bankDate).isEqualTo(LocalDate.parse("2026-07-23"))

        val fromUtc = cmd(maturity = utcDate.plusDays(30)).copy(tradeDate = null, valueDate = utcDate)
        assertThatThrownBy { runBlocking { service.draft(fromUtc, DealFixtures.dealer) } }
            .hasMessageContaining("valueDate must not precede tradeDate")

        val fromBank = cmd(maturity = bankDate.plusDays(30)).copy(tradeDate = null, valueDate = bankDate)
        assertThat(service.draft(fromBank, DealFixtures.dealer).tradeDate).isEqualTo(bankDate)
    }

    private suspend fun bookOnPragueDay(at: java.time.Instant, prague: LocalDate): Deal {
        clock = Clock.fixed(at, ZoneOffset.UTC)
        return book(cmd(maturity = prague.plusDays(7)).copy(tradeDate = prague, valueDate = prague))
    }

    private suspend fun assertTradeDateDefaultsToPrague(at: java.time.Instant, prague: LocalDate) {
        clock = Clock.fixed(at, ZoneOffset.UTC)
        val c = cmd(maturity = prague.plusDays(7)).copy(tradeDate = null, valueDate = prague)
        assertThat(service.draft(c, DealFixtures.dealer).tradeDate).isEqualTo(prague)
    }

    @Test
    fun `booking emits the booked event and posts nothing`(): Unit = runBlocking {
        val b = book()
        assertThat(b.state).isEqualTo(DealState.BOOKED)
        assertThat(ledger.posted).isEmpty()
        assertThat(deals.events.map { it.eventType }).containsExactly("treasury.deal.booked.v1")
    }

    @Test
    fun `exposure of pending and booked placements counts against the next approval`(): Unit = runBlocking {
        book(cmd(principal = "700000.00"))
        val second = service.draft(cmd(principal = "400000.00"), DealFixtures.dealer)
        val pending = service.submit(second.id, DealFixtures.dealer)
        assertThat(pending.limitCheck!!.breached).isTrue()
        assertThatThrownBy { runBlocking { service.approve(second.id, DealFixtures.approver) } }
            .isInstanceOf(LimitBreachedException::class.java)
    }

    @Test
    fun `the simulated market confirms, settles on value date and matures on maturity, posting each once`(): Unit =
        runBlocking {
            val b = book()
            assertThat(service.runSimulatedMarket().moved).describedAs("confirm + settle").isEqualTo(2)
            assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.SETTLED)
            assertThat(deals.findById(b.id)!!.history.map { it.to }).containsSubsequence(
                DealState.BOOKED,
                DealState.CONFIRMED,
                DealState.SETTLED,
            )
            assertThat(service.runSimulatedMarket().moved).isEqualTo(0)
            clock = Clock.offset(clock, java.time.Duration.ofDays(7))
            assertThat(service.runSimulatedMarket().moved).isEqualTo(1)
            assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.MATURED)
            // Maturity first catches the daily accrual up (ADR-0315 D5): seven days, then the maturity.
            assertThat(ledger.posted.map { it.idempotencyKey }).containsExactly(
                "treasury:${b.id}:settled",
                *(1L..7L).map { "treasury:${b.id}:accrued:${monday.plusDays(it)}" }.toTypedArray(),
                "treasury:${b.id}:matured",
            )
            assertThat(deals.findById(b.id)!!.history.last().actor.id).isEqualTo("system:simulated-market")
        }

    @Test
    fun `a failing deal does not stop the simulated market pass, and is reported`(): Unit = runBlocking {
        val a = book()
        val b = book()
        ledger.failFor = a.id
        val run = service.runSimulatedMarket()
        assertThat(run.moved).describedAs("both confirmed, only b settled").isEqualTo(3)
        assertThat(run.failures).hasSize(1)
        assertThat(deals.findById(a.id)!!.state).isEqualTo(DealState.CONFIRMED)
        assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.SETTLED)
    }

    @Test
    fun `positions count settled deals outstanding on the date, per currency`(): Unit = runBlocking {
        book(cmd(principal = "100000.00"))
        book(cmd(principal = "30000.00", product = ProductType.MM_BORROWING))
        book(cmd(principal = "5000000.00", product = ProductType.CNB_DEPOSIT_FACILITY, cp = "CNB", maturity = null))
        assertThat(service.positions(monday).positions.first { it.currency == "CZK" }.placed).isEqualByComparingTo("0")
        service.runSimulatedMarket()
        val czk = service.positions(monday).positions.first { it.currency == "CZK" }
        assertThat(czk.placed).isEqualByComparingTo("100000.00")
        assertThat(czk.borrowed).isEqualByComparingTo("30000.00")
        assertThat(czk.atCnb).isEqualByComparingTo("5000000.00")
        assertThat(czk.net).isEqualByComparingTo("5070000.00")
        assertThat(czk.dealCount).isEqualTo(3)
        assertThat(service.positions(monday.plusDays(1)).positions.first { it.currency == "CZK" }.atCnb)
            .describedAs("the overnight facility has matured by Tuesday").isEqualByComparingTo("0")
    }

    private suspend fun czkOn(d: LocalDate?) = service.positions(d).positions.first { it.currency == "CZK" }

    @Test
    fun `a date up to today is ACTUAL and counts only settled deals, a later date is PROJECTED`(): Unit = runBlocking {
        val today = service.positions(null)
        assertThat(today.asOf).isEqualTo(monday)
        assertThat(today.basis).isEqualTo(PositionBasis.ACTUAL)
        assertThat(today.countedStates).containsExactlyInAnyOrder(DealState.SETTLED, DealState.MATURED)
        val tomorrow = service.positions(monday.plusDays(1))
        assertThat(tomorrow.basis).isEqualTo(PositionBasis.PROJECTED)
        assertThat(tomorrow.today).isEqualTo(monday)
        assertThat(tomorrow.countedStates)
            .containsExactlyInAnyOrder(DealState.SETTLED, DealState.MATURED, DealState.BOOKED, DealState.CONFIRMED)
    }

    @Test
    fun `a concluded forward deal is projected from its value date until its maturity date`(): Unit = runBlocking {
        // Booked today, value Wednesday, matures the Wednesday after: cash has not moved yet.
        book(cmd(principal = "250000.00", value = monday.plusDays(2), maturity = monday.plusDays(9)))
        assertThat(czkOn(monday).placed).describedAs("today is ACTUAL: a booked deal holds no position")
            .isEqualByComparingTo("0")
        assertThat(czkOn(monday.plusDays(1)).placed).describedAs("before the value date").isEqualByComparingTo("0")
        assertThat(czkOn(monday.plusDays(2)).placed).describedAs("on the value date").isEqualByComparingTo("250000.00")
        assertThat(czkOn(monday.plusDays(5)).placed).describedAs("between").isEqualByComparingTo("250000.00")
        assertThat(czkOn(monday.plusDays(5)).dealCount).isEqualTo(1)
        assertThat(czkOn(monday.plusDays(8)).placed).describedAs("the day before maturity")
            .isEqualByComparingTo("250000.00")
        assertThat(czkOn(monday.plusDays(9)).placed).describedAs("on the maturity date it is repaid")
            .isEqualByComparingTo("0")
        assertThat(czkOn(monday.plusDays(9)).dealCount).isEqualTo(0)
    }

    @Test
    fun `a settled deal projects forward until it matures, per currency`(): Unit = runBlocking {
        book(cmd(principal = "100000.00"))
        book(cmd(principal = "40000.00", product = ProductType.MM_BORROWING, currency = "EUR"))
        service.runSimulatedMarket()
        val future = service.positions(monday.plusDays(3))
        assertThat(future.basis).isEqualTo(PositionBasis.PROJECTED)
        val eur = future.positions.first { it.currency == "EUR" }
        assertThat(eur.borrowed).isEqualByComparingTo("40000.00")
        assertThat(eur.net).isEqualByComparingTo("-40000.00")
        assertThat(future.positions.first { it.currency == "CZK" }.placed).isEqualByComparingTo("100000.00")
        assertThat(service.positions(monday.plusDays(7)).positions.all { it.dealCount == 0 }).isTrue()
    }

    @Test
    fun `an unconcluded draft or pending deal is not projected`(): Unit = runBlocking {
        service.draft(cmd(value = monday.plusDays(2)), DealFixtures.dealer)
        val pending = service.draft(cmd(value = monday.plusDays(2)), DealFixtures.dealer)
        service.submit(pending.id, DealFixtures.dealer)
        assertThat(czkOn(monday.plusDays(3)).dealCount).isEqualTo(0)
    }

    @Test
    fun `the accounting day is Prague's, not UTC's`(): Unit = runBlocking {
        // 22:30 UTC on Monday 21 Sep is 00:30 on Tuesday 22 Sep in Prague (CEST, UTC+2).
        clock = Clock.fixed(monday.atTime(22, 30).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
        val report = service.positions(null)
        assertThat(report.today).isEqualTo(monday.plusDays(1))
        assertThat(report.asOf).isEqualTo(monday.plusDays(1))
        assertThat(report.basis).isEqualTo(PositionBasis.ACTUAL)
    }

    @Test
    fun `counterparty view shows limit, exposure and headroom per currency line`(): Unit = runBlocking {
        book(cmd(principal = "250000.00"))
        val a = service.counterparties().first { it.counterparty.id == "SIMBK-A" && it.currency == "CZK" }
        assertThat(a.exposure).isEqualByComparingTo("250000.00")
        assertThat(a.headroom).isEqualByComparingTo("750000.00")
        assertThat(a.utilisationPercent).isEqualByComparingTo("25.00")
        assertThat(a.breached).isFalse()
        assertThat(a.activeOverrides).isEqualTo(0)
    }

    /**
     * #10896: the limit-utilisation view (`counterparties()`) and the booking-time [LimitCheck] both
     * read [DealRepository.exposure] — proving they cannot disagree means proving the view's
     * `exposure` for a counterparty/currency equals what a fresh [com.openbank.treasury.domain.model.LimitCheck]
     * computes for the NEXT deal against the same book. Both numbers come from the identical
     * on-book deals (`Deal.LIMIT_CONSUMING_STATES`), so they must match exactly.
     */
    @Test
    fun `the limit-utilisation view and the booking-time limit check agree on exposure`(): Unit = runBlocking {
        book(cmd(principal = "250000.00"))
        val pendingOnly = service.draft(cmd(principal = "50000.00"), DealFixtures.dealer)
        val pending = service.submit(pendingOnly.id, DealFixtures.dealer)

        val view = service.counterparties().first { it.counterparty.id == "SIMBK-A" && it.currency == "CZK" }
        // the view's exposure already counts BOOKED + PENDING_APPROVAL, exactly like the check.
        assertThat(view.exposure).isEqualByComparingTo("300000.00")
        assertThat(pending.limitCheck!!.exposureBefore).isEqualByComparingTo("250000.00")
        assertThat(pending.limitCheck!!.exposureAfter).isEqualByComparingTo(view.exposure)
    }

    @Test
    fun `an active override counts while PENDING_APPROVAL, and not after booking`(): Unit = runBlocking {
        book(cmd(principal = "700000.00"))
        val second = service.draft(cmd(principal = "400000.00"), DealFixtures.dealer)
        val pending = service.submit(second.id, DealFixtures.dealer)
        assertThat(pending.limitCheck!!.breached).isTrue()

        service.overrideLimit(second.id, "desk head approved, temporary excess", DealFixtures.seniorApprover)
        val afterOverride = service.counterparties().first {
            it.counterparty.id == "SIMBK-A" && it.currency == "CZK"
        }
        assertThat(afterOverride.activeOverrides).isEqualTo(1)
        assertThat(afterOverride.breached).isTrue()

        service.approve(second.id, DealFixtures.approver)
        val afterBooking = service.counterparties().first {
            it.counterparty.id == "SIMBK-A" && it.currency == "CZK"
        }
        assertThat(afterBooking.activeOverrides)
            .describedAs("booking moves the deal off PENDING_APPROVAL; the override is no longer 'active'")
            .isEqualTo(0)
    }

    @Test
    fun `a replayed key returns the deal as it stands, reuse on another command is refused`(): Unit = runBlocking {
        val d = service.draft(cmd(), DealFixtures.dealer, "k-draft")
        assertThat(service.draft(cmd(principal = "999.00"), DealFixtures.dealer, "k-draft").id).isEqualTo(d.id)
        service.submit(d.id, DealFixtures.dealer, "k-submit")
        assertThat(
            service.submit(d.id, DealFixtures.dealer, "k-submit").state,
        ).isEqualTo(DealState.PENDING_APPROVAL)
        assertThatThrownBy { runBlocking { service.cancel(d.id, DealFixtures.dealer, "k-submit") } }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(deals.rows).hasSize(1)
    }

    // --- ADR-0315 D5: daily accrual --------------------------------------------------------------

    @Test
    fun `accrual posts each missing day once, and a second pass the same day posts nothing`(): Unit = runBlocking {
        val b = book()
        service.runSimulatedMarket() // settles on the value date
        clock = Clock.offset(clock, java.time.Duration.ofDays(3))
        assertThat(service.accrueInterest(LocalDate.now(clock)).journals).isEqualTo(3)
        assertThat(service.accrueInterest(LocalDate.now(clock)).journals).isEqualTo(0)
        val accruals = ledger.posted.filter { it.event == PostingEvent.ACCRUED }
        assertThat(accruals.map { it.idempotencyKey }).containsExactly(
            "treasury:${b.id}:accrued:${monday.plusDays(1)}",
            "treasury:${b.id}:accrued:${monday.plusDays(2)}",
            "treasury:${b.id}:accrued:${monday.plusDays(3)}",
        )
    }

    @Test
    fun `after a full accrual run the maturity books nothing more to income`(): Unit = runBlocking {
        val b = book()
        service.runSimulatedMarket()
        clock = Clock.offset(clock, java.time.Duration.ofDays(7))
        service.accrueInterest(LocalDate.now(clock))
        service.runSimulatedMarket() // matures
        val deal = deals.findById(b.id)!!
        val accrued = ledger.posted.filter { it.event == PostingEvent.ACCRUED }.sumOf { it.lines.first().amount }
        assertThat(accrued).isEqualByComparingTo(deal.interest)
        val maturity = ledger.posted.single { it.event == PostingEvent.MATURED }
        assertThat(maturity.lines.map { it.glCode() }).doesNotContain("4200").contains("1520")
    }

    @Test
    fun `reversing a settled deal unwinds what had accrued`(): Unit = runBlocking {
        val b = book()
        service.runSimulatedMarket()
        clock = Clock.offset(clock, java.time.Duration.ofDays(2))
        service.accrueInterest(LocalDate.now(clock))
        service.reverse(b.id, "test", DealFixtures.approver)
        val accrued = ledger.posted.filter { it.event == PostingEvent.ACCRUED }.sumOf { it.lines.first().amount }
        val reversal = ledger.posted.single { it.event == PostingEvent.REVERSED }
        val unwound = reversal.lines.single { it.glCode() == "4200" }
        assertThat(unwound.amount).isEqualByComparingTo(accrued)
    }

    @Test
    fun `a reversal offsets the accounts the settlement landed on even after the ledger map is re-pointed`(): Unit =
        runBlocking {
            val b = book()
            service.runSimulatedMarket()
            val settled = ledger.posted.single { it.event == PostingEvent.SETTLED }
            val landedOn = settled.lines.associate {
                Triple(it.accountingClass, it.role, it.currency) to ledger.resolve(it)
            }
            // A reviewed migration re-points every class between the settlement and its reversal.
            ledger.mapGeneration = 2
            service.reverse(b.id, "test", DealFixtures.approver)
            val reversal = ledger.posted.single { it.event == PostingEvent.REVERSED }
            reversal.lines.forEach {
                assertThat(it.glAccountId)
                    .describedAs("${it.accountingClass}/${it.role}/${it.currency} must keep the settlement's account")
                    .isEqualTo(landedOn.getValue(Triple(it.accountingClass, it.role, it.currency)))
                // and re-resolving the class NOW would have been a different account: not vacuous
                assertThat(it.glAccountId).isNotEqualTo(ledger.resolve(it.copy(glAccountId = null)))
            }
        }

    @Test
    fun `a reversal also pins the accrued-interest unwind to the accounts the accruals landed on`(): Unit =
        runBlocking {
            val b = book()
            service.runSimulatedMarket()
            clock = Clock.offset(clock, java.time.Duration.ofDays(2))
            service.accrueInterest(LocalDate.now(clock))
            val accrual = ledger.posted.first { it.event == PostingEvent.ACCRUED }
            val accruedOn = accrual.lines.associate {
                Triple(it.accountingClass, it.role, it.currency) to
                    ledger.resolve(it)
            }
            ledger.mapGeneration = 2
            service.reverse(b.id, "test", DealFixtures.approver)
            val reversal = ledger.posted.single { it.event == PostingEvent.REVERSED }
            val unwind = reversal.lines.filter { Triple(it.accountingClass, it.role, it.currency) in accruedOn }
            assertThat(unwind).isNotEmpty()
            unwind.forEach {
                assertThat(
                    it.glAccountId,
                ).isEqualTo(accruedOn.getValue(Triple(it.accountingClass, it.role, it.currency)))
            }
        }

    @Test
    fun `a failing deal does not stop the accrual pass, and is reported`(): Unit = runBlocking {
        val a = book()
        val b = book(cmd(principal = "50000.00"))
        service.runSimulatedMarket()
        clock = Clock.offset(clock, java.time.Duration.ofDays(1))
        ledger.failFor = a.id
        val run = service.accrueInterest(LocalDate.now(clock))
        assertThat(run.failures).hasSize(1)
        assertThat(run.journals).isEqualTo(1)
        assertThat(ledger.posted.filter { it.event == PostingEvent.ACCRUED }.map { it.dealId }).containsExactly(b.id)
    }

    @Test
    fun `a fatal error while accruing a deal escapes instead of becoming a deal failure`(): Unit = runBlocking {
        book()
        service.runSimulatedMarket()
        clock = Clock.offset(clock, java.time.Duration.ofDays(1))
        val fatal = AssertionError("fatal accrual failure")
        ledger.beforePost = { throw fatal }

        assertThatThrownBy { runBlocking { service.accrueInterest(LocalDate.now(clock)) } }.isSameAs(fatal)
    }

    // --- #13882 review: day-close evidence the service must keep -----------------------------------

    @Test
    fun `the pass deadline is checked before every accrual day, not only between deals`(): Unit = runBlocking {
        val b = book()
        service.runSimulatedMarket()
        val start = clock.instant().plus(java.time.Duration.ofDays(3))
        var now = start
        clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant() = now
        }
        // Each accepted post takes an hour: day 1 at t0, day 2 at t0+1h, day 3 would start past the deadline.
        ledger.onPost = { now = now.plus(java.time.Duration.ofHours(1)) }
        val run = service.accrueInterest(LocalDate.ofInstant(start, ZoneOffset.UTC), start.plusSeconds(90 * 60))
        ledger.onPost = {}
        assertThat(ledger.posted.filter { it.dealId == b.id && it.event == PostingEvent.ACCRUED }).hasSize(2)
        assertThat(run.unassessed).isEqualTo(1)
        assertThat(run.deals).isZero()
    }

    @Test
    fun `an accrual journal is recorded with its own day as the value date`(): Unit = runBlocking {
        val b = book()
        service.runSimulatedMarket()
        clock = Clock.offset(clock, java.time.Duration.ofDays(2))
        service.accrueInterest(LocalDate.now(clock))
        val accruals = deals.journals.filter { it.dealId == b.id && it.event == PostingEvent.ACCRUED }
        assertThat(accruals.map { it.valueDate }).containsExactly(monday.plusDays(1), monday.plusDays(2))
        accruals.forEach { assertThat(ledger.entryDates.getValue(it.idempotencyKey)).isEqualTo(it.valueDate) }
    }

    @Test
    fun `an accepted settlement stays recorded when the state change rolls back, once`(): Unit = runBlocking {
        confirmationRequired = false
        val b = book()
        deals.failNextSave = true
        assertThatThrownBy { runBlocking { service.settle(b.id, DealFixtures.approver) } }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(deals.journals.filter { it.dealId == b.id && it.event == PostingEvent.SETTLED }).hasSize(1)
        assertThat(service.settle(b.id, DealFixtures.approver).state).isEqualTo(DealState.SETTLED)
        assertThat(deals.journals.filter { it.dealId == b.id && it.event == PostingEvent.SETTLED }).hasSize(1)
    }

    @Test
    fun `a late journal is counted once - never for a refused post or a replay of a recorded key`(): Unit =
        runBlocking {
            confirmationRequired = false
            val a = book()
            val b = book(cmd(principal = "50000.00"))
            clock = Clock.offset(clock, java.time.Duration.ofDays(3)) // both value dates have ended
            ledger.failFor = b.id
            assertThatThrownBy { runBlocking { service.settle(b.id, DealFixtures.approver) } }
            ledger.failFor = null
            deals.failNextSave = true
            assertThatThrownBy { runBlocking { service.settle(a.id, DealFixtures.approver) } }
            assertThat(lateCounts[PostingEvent.SETTLED]).isEqualTo(1)
            service.settle(a.id, DealFixtures.approver) // replays the recorded key
            assertThat(lateCounts[PostingEvent.SETTLED]).isEqualTo(1)
        }

    // --- #10896: FX spot ---------------------------------------------------------------------------

    @Test
    fun `an FX spot defaults to T+2 and is checked against the CZK limit by its CZK equivalent`(): Unit = runBlocking {
        book(cmd(principal = "700000.00")) // a CZK placement: 700k of the 1M CZK limit
        val d = service.draft(fx(eur = "10000.00", rate = "25.000000"), DealFixtures.dealer)
        assertThat(d.valueDate).isEqualTo(monday.plusDays(2))
        assertThat(d.maturityDate).isEqualTo(d.valueDate)
        val pending = service.submit(d.id, DealFixtures.dealer)
        assertThat(pending.limitCheck!!.currency).isEqualTo("CZK")
        assertThat(pending.limitCheck!!.dealAmount).isEqualByComparingTo("250000.00")
        assertThat(pending.limitCheck!!.exposureBefore).isEqualByComparingTo("700000.00")
        assertThat(pending.limitCheck!!.breached).isFalse()
        // The same EUR amount at a rate that pushes the CZK leg past the headroom breaches.
        val big = service.draft(fx(eur = "20000.00", rate = "25.000000"), DealFixtures.dealer)
        assertThat(service.submit(big.id, DealFixtures.dealer).limitCheck!!.breached)
            .describedAs("500k CZK on top of 700k + 250k exceeds 1M").isTrue()
        assertThatThrownBy { runBlocking { service.approve(big.id, DealFixtures.approver) } }
            .isInstanceOf(LimitBreachedException::class.java)
    }

    @Test
    fun `an FX spot drafted on a Friday values on the next Tuesday`(): Unit = runBlocking {
        // The Friday a week after DealFixtures.FRIDAY: the Monday after FRIDAY itself is a CERTIS holiday
        // (2026-09-28), which is exercised in FxSpotTest; this case is about the weekend alone.
        val friday = DealFixtures.FRIDAY.plusDays(7)
        clock = Clock.fixed(friday.atTime(9, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
        assertThat(service.draft(fx(), DealFixtures.dealer).valueDate).isEqualTo(friday.plusDays(4))
    }

    @Test
    fun `an FX spot settles both legs once on its value date and never matures`(): Unit = runBlocking {
        val b = book(fx(eur = "1000.00", rate = "24.915000"))
        assertThat(deals.events.single().payload).contains("\"fxSide\":\"BUY\"").contains("\"counterAmount\":24915.00")
        assertThat(service.runSimulatedMarket().moved).describedAs("confirmed, not yet settled").isEqualTo(1)
        clock = Clock.offset(clock, java.time.Duration.ofDays(2))
        assertThat(service.runSimulatedMarket().moved).isEqualTo(1)
        val settlement = ledger.posted.single()
        assertThat(settlement.idempotencyKey).isEqualTo("treasury:${b.id}:settled")
        assertThat(settlement.lines.map { "${it.side} ${it.glCode()} ${it.amount.toPlainString()} ${it.currency}" })
            .containsExactly(
                "DEBIT 1002 1000.00 EUR",
                "CREDIT 1991 1000.00 EUR",
                "DEBIT 1990 24915.00 CZK",
                "CREDIT 1001 24915.00 CZK",
            )
        clock = Clock.offset(clock, java.time.Duration.ofDays(30))
        assertThat(
            service.runSimulatedMarket().moved,
        ).describedAs("a settled spot is not due for maturity").isEqualTo(0)
        assertThat(service.accrueInterest(LocalDate.now(clock)).journals).isEqualTo(0)
        assertThatThrownBy { runBlocking { service.mature(b.id, DealFixtures.approver) } }
            .isInstanceOf(IllegalStateException::class.java)
        assertThat(ledger.posted).hasSize(1)
        val czk = service.counterparties().first { it.counterparty.id == "SIMBK-A" && it.currency == "CZK" }
        assertThat(czk.exposure).describedAs("settlement releases the limit").isEqualByComparingTo("0")
    }

    @Test
    fun `reversing a settled FX spot posts the flipped four legs`(): Unit = runBlocking {
        val b = book(fx(side = FxSide.SELL))
        clock = Clock.offset(clock, java.time.Duration.ofDays(2))
        service.runSimulatedMarket()
        service.reverse(b.id, "wrong side", DealFixtures.approver)
        val (settled, reversed) = ledger.posted
        assertThat(settled.lines.first().let { it.side to it.glCode() }).isEqualTo(Side.CREDIT to "1002")
        assertThat(reversed.lines.map { it.glCode() to it.side }).isEqualTo(
            settled.lines.map { it.glCode() to (if (it.side == Side.DEBIT) Side.CREDIT else Side.DEBIT) },
        )
        assertThat(deals.events.last().eventType).isEqualTo("treasury.deal.reversed.v1")
        assertThat(deals.events.last().payload).contains("\"fxSide\":\"SELL\"")
    }

    @Test
    fun `the rate check is off by default, and when on flags - never blocks - a rate outside tolerance`(): Unit =
        runBlocking {
            assertThat(service.draft(fx(), DealFixtures.dealer).fx!!.rateFlag).isNull()
            tolerance = FxRateTolerance(true, BigDecimal("1.0"))
            fxMid = FxMidRatePort { ccy, _ -> if (ccy == "EUR") BigDecimal("25.00") else null }
            val within = service.draft(fx(rate = "25.200000"), DealFixtures.dealer)
            assertThat(within.fx!!.rateFlag).isNull()
            assertThat(within.fx!!.midRate).isEqualByComparingTo("25.00")
            val off = service.draft(fx(rate = "26.000000"), DealFixtures.dealer)
            assertThat(off.fx!!.rateFlag).contains("deviates 4.0000 %")
            assertThat(off.history.last().note).startsWith("rate flagged:")
            assertThat(service.submit(off.id, DealFixtures.dealer).state).isEqualTo(DealState.PENDING_APPROVAL)
            fxMid = FxMidRatePort.NONE
            assertThat(service.draft(fx(), DealFixtures.dealer).fx!!.rateFlag).contains("mid unavailable")
        }

    @Test
    fun `an edit cannot launder an off-market rate - edit and submit flag it exactly as a create would`(): Unit =
        runBlocking {
            tolerance = FxRateTolerance(true, BigDecimal("1.0"))
            fxMid = FxMidRatePort { ccy, _ -> if (ccy == "EUR") BigDecimal("25.00") else null }
            val fair = service.draft(fx(rate = "25.000000"), DealFixtures.dealer)
            assertThat(fair.fx!!.rateFlag).isNull()
            val edited = service.editDraft(fair.id, fx(rate = "27.500000"), DealFixtures.dealer)
            val created = service.draft(fx(rate = "27.500000"), DealFixtures.dealer)
            assertThat(edited.fx!!.rateFlag).isNotNull().isEqualTo(created.fx!!.rateFlag)
            // Submit re-runs the same check: a flag can never be missing on the deal the approver sees.
            val submitted = service.submit(edited.id, DealFixtures.dealer)
            assertThat(submitted.fx!!.rateFlag).isEqualTo(created.fx!!.rateFlag)
            assertThat(submitted.history.count { it.note?.startsWith("rate flagged:") == true }).isEqualTo(1)
        }

    // --- ADR-0315 D2: CONFIRMED ------------------------------------------------------------------

    @Test
    fun `a back-office confirm emits the confirmed event via the outbox and posts nothing`(): Unit = runBlocking {
        val b = book()
        val c = service.confirm(b.id, "CPTY-42", DealFixtures.approver, "k-confirm")
        assertThat(c.state).isEqualTo(DealState.CONFIRMED)
        assertThat(ledger.posted).isEmpty()
        val event = deals.events.last()
        assertThat(event.eventType).isEqualTo("treasury.deal.confirmed.v1")
        assertThat(event.payload).contains("\"confirmedBy\":\"adam.approver\"").contains("\"simulated\":false")
        // A replay of the key answers with the deal as it stands, and emits nothing more.
        assertThat(service.confirm(b.id, "CPTY-42", DealFixtures.approver, "k-confirm").state)
            .isEqualTo(DealState.CONFIRMED)
        assertThat(deals.events.count { it.eventType == "treasury.deal.confirmed.v1" }).isEqualTo(1)
    }

    @Test
    fun `the simulated confirmation is labelled simulated on the event`(): Unit = runBlocking {
        book()
        service.runSimulatedMarket()
        assertThat(deals.events.single { it.eventType == "treasury.deal.confirmed.v1" }.payload)
            .contains("\"simulated\":true")
            .contains("\"confirmedBy\":\"system:simulated-market\"")
    }

    @Test
    fun `with confirmation required a BOOKED deal is refused settlement until confirmed`(): Unit = runBlocking {
        val b = book()
        assertThatThrownBy { runBlocking { service.settle(b.id, DealFixtures.approver) } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("confirmation is required")
        assertThat(ledger.posted).describedAs("a refused settlement posts nothing").isEmpty()
        service.confirm(b.id, null, DealFixtures.approver)
        assertThat(service.settle(b.id, DealFixtures.approver).state).isEqualTo(DealState.SETTLED)
    }

    @Test
    fun `with confirmation not required a legacy BOOKED deal settles directly, manually and in the market`(): Unit =
        runBlocking {
            confirmationRequired = false
            val manual = book()
            assertThat(service.settle(manual.id, DealFixtures.approver).state).isEqualTo(DealState.SETTLED)
            assertThat(deals.findById(manual.id)!!.history.map { it.to }).doesNotContain(DealState.CONFIRMED)
            val market = book(cmd(principal = "1000.00"))
            service.runSimulatedMarket()
            assertThat(deals.findById(market.id)!!.state).isEqualTo(DealState.SETTLED)
        }

    @Test
    fun `an agent cannot confirm through the use case either`(): Unit = runBlocking {
        val b = book()
        assertThatThrownBy { runBlocking { service.confirm(b.id, null, DealFixtures.agent) } }
            .isInstanceOf(com.openbank.treasury.domain.model.ActorNotPermittedException::class.java)
        assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.BOOKED)
        assertThat(deals.events.map { it.eventType }).doesNotContain("treasury.deal.confirmed.v1")
    }

    // --- ADR-0315 D9: simulated counterparties quote, and confirm only at their quote -------------

    private fun mm(rate: String, product: ProductType = ProductType.MM_PLACEMENT, cp: String = "SIMBK-A") =
        DraftDealCommand(
            product, cp, "CZK",
            BigDecimal(
                "1000.00",
            ),
            BigDecimal(rate), null, monday, monday.plusDays(30), null,
        )

    @Test
    fun `the quote board lists synthetic banks with a spread, off the latest curve set`(): Unit = runBlocking {
        quotesOn()
        val board = quotes!!.quotes(ProductType.MM_PLACEMENT, "CZK", 30)
        assertThat(
            board.quotes.map {
                it.counterpartyId
            },
        ).describedAs("the central bank never quotes").containsExactly("SIMBK-A")
        val q = board.quotes.single()
        assertThat(q.bid).isEqualByComparingTo("3.4070")
        assertThat(q.ask).isEqualByComparingTo("3.5070")
        assertThat(q.synthetic).isTrue()
    }

    @Test
    fun `quotes are refused while off, for an unquoted product, and unavailable without a curve set`(): Unit =
        runBlocking {
            val off = SimulatedQuoteService(curvePort, cps, mapOf("SIMBK-A" to 5), enabled = false)
            assertThatThrownBy { runBlocking { off.quotes(ProductType.MM_PLACEMENT, "CZK", 30) } }
                .isInstanceOf(IllegalStateException::class.java)
            quotesOn()
            assertThatThrownBy { runBlocking { quotes!!.quotes(ProductType.FX_SPOT, "CZK", 30) } }
                .isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { runBlocking { quotes!!.quotes(ProductType.MM_PLACEMENT, "CZK", 366) } }
                .isInstanceOf(IllegalArgumentException::class.java)
            curveSet = null
            assertThatThrownBy { runBlocking { quotes!!.quotes(ProductType.MM_PLACEMENT, "CZK", 30) } }
                .isInstanceOf(QuoteUnavailableException::class.java)
        }

    @Test
    fun `the simulated counterparty confirms a deal struck at its quote and declines one struck off it`(): Unit =
        runBlocking {
            quotesOn()
            val atBid = book(mm("3.40"))
            val overBid = book(mm("3.60"))
            val borrowAtAsk = book(mm("3.51", product = ProductType.MM_BORROWING))
            val run = service.runSimulatedMarket()
            assertThat(run.declined).isEqualTo(1)
            assertThat(run.failures).isEmpty()
            assertThat(deals.findById(atBid.id)!!.state).isEqualTo(DealState.SETTLED)
            assertThat(deals.findById(borrowAtAsk.id)!!.state).isEqualTo(DealState.SETTLED)
            assertThat(deals.findById(overBid.id)!!.state).describedAs("left for a person").isEqualTo(DealState.BOOKED)
            val note = deals.findById(atBid.id)!!.history.single { it.to == DealState.CONFIRMED }.note
            assertThat(note).contains("synthetic quote bid 3.4070 / ask 3.5070").contains("CZEONIA")
            assertThat(ledger.posted.map { it.dealId }).doesNotContain(overBid.id)
        }

    @Test
    fun `an unquoted deal - the central bank - is confirmed as before quotes existed`(): Unit = runBlocking {
        quotesOn()
        val cnb =
            book(cmd(principal = "5000.00", product = ProductType.CNB_DEPOSIT_FACILITY, cp = "CNB", maturity = null))
        service.runSimulatedMarket()
        assertThat(deals.findById(cnb.id)!!.state).isEqualTo(DealState.SETTLED)
    }

    @Test
    fun `an unreadable curve is a reported failure, never a silent confirmation`(): Unit = runBlocking {
        quotesOn()
        val b = book(mm("3.40"))
        curvesDown = true
        val run = service.runSimulatedMarket()
        assertThat(run.failures.single()).isInstanceOf(QuoteUnavailableException::class.java)
        assertThat(deals.findById(b.id)!!.state).isEqualTo(DealState.BOOKED)
    }

    @Test
    fun `a money-market draft without a value date is refused`(): Unit = runBlocking {
        val noDate = cmd().copy(valueDate = null)
        assertThatThrownBy { runBlocking { service.draft(noDate, DealFixtures.dealer) } }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
