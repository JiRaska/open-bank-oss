// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccrualIntent
import com.openbank.lending.application.port.out.AccrualPostingReceipt
import com.openbank.lending.application.port.out.CollateralRepository
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerPostResult
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LedgerReceipt
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.application.port.out.PreparedAccrualPosting
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.domain.model.ForbearanceAssessment
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanExitKind
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.infrastructure.adapter.LedgerAnswers
import com.openbank.lending.infrastructure.compliance.CompliancePackGuard
import com.openbank.lending.infrastructure.persistence.entity.SettlementQuoteEntity
import com.openbank.lending.infrastructure.persistence.repository.SettlementQuoteRepository
import com.openbank.lending.infrastructure.rest.terminationRefusal
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.compliance.CompiledCompliancePack
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.catchThrowable
import org.assertj.core.api.SoftAssertions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Settlement and withdrawal commit their amounts once and replay them (#20399), over in-memory state. */
class LoanExitTest {
    private class MovableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }

    private fun eur(v: String) = Money.of(v, "EUR")

    private val clock = MovableClock(Instant.parse("2026-08-10T10:00:00Z"))
    private var loan = Loan(
        applicationId = LoanApplicationId.random(),
        partyId = UUID.randomUUID(),
        principal = eur("12000.00"),
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 12,
        method = AmortizationMethod.ANNUITY,
        firstDueDate = LocalDate.parse("2026-09-01"),
        status = LoanStatus.SETTLEMENT_QUOTED,
        disbursedAt = OffsetDateTime.parse("2026-08-01T00:00:00Z"),
        createdAt = OffsetDateTime.parse("2026-08-01T00:00:00Z"),
    )
    private val quote = SettlementQuoteEntity().apply {
        id = UUID.randomUUID()
        loanId = loan.id.value
        validUntil = LocalDate.parse("2026-08-12")
        outstandingPrincipal = BigDecimal("12000.00")
        compensation = BigDecimal("120.00")
        total = BigDecimal("12120.00")
        currency = "EUR"
    }

    private val receipts = InMemoryLoanRepayments()
    private val attempts = mutableListOf<LedgerPosting>()
    private val taints = mutableListOf<Boolean>()
    private val booked = linkedMapOf<String, LedgerPosting>()
    private val transitions = mutableListOf<String>()
    private var failing: String? = null
    private var updateFails = false
    private var ledgerCall: () -> Unit = {}

    private val loans = mockk<LoanRepository>()
    private val applications = mockk<LoanApplicationRepository>()
    private val installments = mockk<InstallmentRepository>()
    private val collateral = mockk<CollateralRepository>()
    private val ledger = mockk<LedgerPostingPort>()
    private val events = mockk<LoanEventEmitter>()
    private val guard = mockk<CompliancePackGuard>()
    private val quotes = mockk<SettlementQuoteRepository>()
    private val provisioning = mockk<ProvisioningRepository>()
    private val meters = SimpleMeterRegistry()
    private var rows = emptyList<LoanInstallment>()
    private val accruals = InMemoryAccrualProgress { id ->
        rows = rows.map { if (it.id == id) it.copy(interestAccrued = true) else it }
    }
    private val service = TerminationService(
        loans, applications, installments, collateral, ledger, events, guard, quotes, clock, provisioning,
    ).also {
        it.repayments = receipts
        it.accruals = accruals
        it.meters = meters
    }

    @BeforeEach
    fun stub() {
        every { loans.findById(any()) } answers { Uni.createFrom().item(loan) }
        every { loans.withLocked<Any>(any(), any()) } answers {
            loans.findById(firstArg()).flatMap(secondArg<(Loan?) -> Uni<Any>>())
        }
        every { loans.update(any()) } answers {
            val before = loan.status
            if (updateFails) error("the database is gone")
            loan = firstArg()
            if (loan.status != before) transitions += loan.status.name
            Uni.createFrom().item(loan)
        }
        every { applications.findById(any()) } returns Uni.createFrom().item(mockk<LoanApplication>(relaxed = true))
        every { guard.resolveOriginationPack(any(), any()) } returns
            mockk<CompiledCompliancePack> { every { pack.coolingOffDays } returns 14 }
        every { installments.findByLoan(any()) } answers { Uni.createFrom().item(rows) }
        every { collateral.findByLoan(any()) } returns Uni.createFrom().item(emptyList())
        every { events.emit(any()) } returns Uni.createFrom().item(Unit)
        every { provisioning.findLatestByLoan(any()) } returns Uni.createFrom().nullItem()
        every { quotes.findLatestUnsettled(any()) } answers {
            Uni.createFrom().item(quote.takeIf { it.settledAt == null })
        }
        every { quotes.markSettled(quote.id, any()) } answers {
            quote.settledAt = secondArg()
            Uni.createFrom().item(1)
        }
        // Like ledger-service: a repeated reference is answered with the first journal, whatever the amount.
        every { ledger.postForReceipt(any()) } answers {
            val posting = firstArg<LedgerPosting>()
            ledgerCall()
            attempts += posting
            taints += SyntheticTaintKafkaRail.currentlyTainted()
            if (posting.reference == failing) {
                Uni.createFrom().failure(IllegalStateException("no answer from internal-host"))
            } else {
                val earlier = booked.putIfAbsent(posting.reference, posting)
                val result = if (earlier == null) LedgerPostResult.POSTED else LedgerPostResult.REPLAYED
                Uni.createFrom().item(LedgerReceipt(result, (earlier ?: posting).amount))
            }
        }
    }

    private fun settle() = service.settle(loan.id, "officer").await().indefinitely()

    private fun withdraw() = service.withdraw(loan.id, "customer").await().indefinitely()

    private fun amounts() = booked.mapValues { it.value.amount }

    @Test
    fun `a settlement is finished with the committed amounts even after its quote expired`() {
        failing = "settle-${quote.id}-compensation"
        assertThatThrownBy { settle() }.isInstanceOf(LoanExitIncompleteException::class.java)
        assertThat(loan.status).isEqualTo(LoanStatus.SETTLEMENT_QUOTED)
        assertThat(quote.settledAt).isNull()
        failing = null
        clock.now += Duration.ofDays(5)
        // What a new decision would read by now.
        quote.compensation = BigDecimal("1.00")

        assertThat(settle().status).isEqualTo(LoanStatus.CLOSED)

        assertThat(amounts()).isEqualTo(
            mapOf(
                "settle-${quote.id}-principal" to eur("12000.00"),
                "settle-${quote.id}-compensation" to eur("120.00"),
            ),
        )
        // Every attempt sent the ledger the same amount under one reference.
        assertThat(attempts.map { it.reference to it.amount }.toSet()).hasSize(2)
        assertThat(attempts.map { it.valueDate }.toSet()).containsExactly(LocalDate.parse("2026-08-10"))
        assertThat(attempts.last().accountingDate).isEqualTo(LocalDate.parse("2026-08-15"))
        assertThat(quote.settledAt).isNotNull()
        assertThat(receipts.exits.getValue(loan.id).completedAt).isNotNull()
    }

    @Test
    fun `a withdrawal retried after the window closed books the interest of the day it was asked for`() {
        loan = loan.copy(status = LoanStatus.ACTIVE)
        failing = "withdraw-interest-${loan.id.value}"
        assertThatThrownBy { withdraw() }.isInstanceOf(LoanExitIncompleteException::class.java)
        val committed = receipts.exits.getValue(loan.id)
        failing = null
        clock.now += Duration.ofDays(30)

        assertThat(withdraw().status).isEqualTo(LoanStatus.UNWOUND)

        assertThat(committed.charge.amount.isPositive()).isTrue()
        assertThat(amounts()).isEqualTo(
            mapOf(
                "withdraw-${loan.id.value}" to eur("12000.00"),
                "withdraw-interest-${loan.id.value}" to committed.charge.amount,
            ),
        )
    }

    /** An accrual the pass began and did not confirm; what the ledger answers to it is up to [answer]. */
    private fun unfinishedAccrual(answer: (PreparedAccrualPosting) -> Uni<AccrualPostingReceipt>) {
        loan = loan.copy(status = LoanStatus.ACTIVE)
        val row = LoanInstallment(
            loanId = loan.id,
            number = 1,
            dueDate = LocalDate.parse("2026-08-09"),
            openingBalance = eur("12000.00"),
            principal = eur("946.19"),
            interest = eur("120.00"),
            payment = eur("1066.19"),
            closingBalance = eur("11053.81"),
        )
        rows = listOf(row)
        val sent = PreparedAccrualPosting(
            "loan:${loan.id.value}:inst:1:accrual",
            UUID.randomUUID(),
            LocalDate.parse("2026-08-10"),
            "{}",
        )
        accruals.intents[row.id] = AccrualIntent(row.id, LocalDate.parse("2026-08-10"), sent, completed = false)
        every { ledger.postPreparedAccrual(any()) } answers { answer(firstArg()) }
    }

    @Test
    fun `a withdrawal finishes a begun accrual first and does not recognize its interest again`() {
        val replayed = mutableListOf<Pair<PreparedAccrualPosting, Boolean>>()
        unfinishedAccrual {
            replayed += it to SyntheticTaintKafkaRail.currentlyTainted()
            Uni.createFrom().item(AccrualPostingReceipt(UUID.randomUUID(), it.transactionId, it.accountingDate))
        }
        val begun = accruals.intents.values.single().posting!!

        val withdrawn = runBlocking { SyntheticTaintKafkaRail.withTaint(true) { withdraw() } }

        assertThat(withdrawn.status).isEqualTo(LoanStatus.UNWOUND)
        // The nine days drawn earned less than the 120.00 the accrual recognized.
        assertThat(amounts()).isEqualTo(mapOf("withdraw-${loan.id.value}" to eur("12000.00")))
        assertThat(replayed).containsExactly(begun to false)
        assertThat(accruals.intents.values.single().completed).isTrue()
    }

    @Test
    fun `a withdrawal is refused and not recorded while a begun accrual cannot be finished`() {
        unfinishedAccrual { Uni.createFrom().failure(IllegalStateException("no answer from internal-host")) }

        val refusal = terminationRefusal(catchThrowable { withdraw() })

        assertThat(refusal.status).isEqualTo(409)
        assertThat(refusal.entity.toString()).contains("ACCRUAL_IN_PROGRESS").doesNotContain("internal-host")
        assertThat(receipts.exits).isEmpty()
        assertThat(booked).isEmpty()
        assertThat(loan.status).isEqualTo(LoanStatus.ACTIVE)
    }

    @Test
    fun `an open withdrawal is replayed without looking at accruals`() {
        loan = loan.copy(status = LoanStatus.ACTIVE)
        failing = "withdraw-interest-${loan.id.value}"
        assertThatThrownBy { withdraw() }.isInstanceOf(LoanExitIncompleteException::class.java)
        val committed = receipts.exits.getValue(loan.id)
        failing = null
        unfinishedAccrual { error("must not be posted") }

        assertThat(withdraw().status).isEqualTo(LoanStatus.UNWOUND)

        assertThat(amounts()).containsEntry("withdraw-interest-${loan.id.value}", committed.charge.amount)
    }

    @Test
    fun `the amounts are committed before the first posting`() {
        var openAtFirstCall: Boolean? = null
        ledgerCall = { openAtFirstCall = openAtFirstCall ?: (loan.id in receipts.exits) }

        settle()

        assertThat(openAtFirstCall).isTrue()
    }

    @Test
    fun `an exit another request finished meanwhile is not finished again`() {
        var nested = false
        ledgerCall = {
            if (!nested) {
                nested = true
                CompletableFuture.supplyAsync { settle() }.join()
            }
        }

        assertThat(settle().status).isEqualTo(LoanStatus.CLOSED)

        assertThat(transitions).containsExactly("SETTLED", "CLOSED")
        assertThat(earlierJournals("different")).isZero()
        assertThat(booked).hasSize(2)
    }

    private fun earlierJournals(amount: String) =
        meters.find("openbank.lending.exit.earlier.journal").tag("amount", amount).counter()?.count() ?: 0.0

    private fun journalOfTheOldVersion(amount: String) {
        val reference = "settle-${quote.id}-principal"
        booked[reference] = LedgerPosting(reference, loan.partyId, eur(amount), PostingKind.SETTLEMENT)
    }

    @Test
    fun `a journal the previous version left under the reference is reported with whether its amount fits`() {
        journalOfTheOldVersion("11900.00")

        settle()

        assertThat(earlierJournals("different")).isEqualTo(1.0)
        assertThat(earlierJournals("same")).isZero()
    }

    @Test
    fun `a different amount is reported on a retry too`() {
        failing = "settle-${quote.id}-principal"
        assertThatThrownBy { settle() }.isInstanceOf(LoanExitIncompleteException::class.java)
        failing = null
        journalOfTheOldVersion("11900.00")
        settle()
        assertThat(earlierJournals("different")).isEqualTo(1.0)
    }

    @Test
    fun `an exit is completed when the amount in the ledger's answer cannot be read`() {
        val softly = SoftAssertions()
        LedgerAnswers.unreadable.forEach { (case, lines) ->
            loan = loan.copy(status = LoanStatus.SETTLEMENT_QUOTED)
            quote.settledAt = null
            receipts.exits.clear()
            val adapter = LedgerAnswers.adapter(lines, clock)
            every { ledger.postForReceipt(any()) } answers { adapter.postForReceipt(firstArg()) }
            val before = earlierJournals("unknown")

            softly.assertThatCode { settle() }.describedAs("[$case]").doesNotThrowAnyException()
            softly.assertThat(loan.status).describedAs("[$case]").isEqualTo(LoanStatus.CLOSED)
            softly.assertThat(earlierJournals("unknown") - before).describedAs("[$case]").isEqualTo(2.0)
        }
        softly.assertAll()
    }

    @Test
    fun `an equal journal under the reference is reported on the first attempt`() {
        journalOfTheOldVersion("12000.00")

        settle()

        assertThat(earlierJournals("same")).isEqualTo(1.0)
        assertThat(earlierJournals("different")).isZero()
    }

    @Test
    fun `a retry after a failure between the postings and the completion reports nothing`() {
        updateFails = true
        assertThatThrownBy { settle() }.isInstanceOf(LoanExitIncompleteException::class.java)
        assertThat(booked).hasSize(2)
        updateFails = false

        // The in-memory receipt has no transaction, so the failed completion is undone by hand.
        receipts.exits.computeIfPresent(loan.id) { _, exit -> exit.copy(completedAt = null) }
        assertThat(settle().status).isEqualTo(LoanStatus.CLOSED)

        assertThat(attempts).hasSize(4)
        assertThat(meters.find("openbank.lending.exit.earlier.journal").counters()).isEmpty()
    }

    @Test
    fun `an exit is posted as real or synthetic as it was decided, whoever retries it`() {
        listOf(true, false).forEach { decidedAs ->
            loan = loan.copy(status = LoanStatus.SETTLEMENT_QUOTED)
            quote.settledAt = null
            receipts.exits.clear()
            taints.clear()
            failing = "settle-${quote.id}-compensation"
            assertThatThrownBy { settleAs(decidedAs) }.isInstanceOf(LoanExitIncompleteException::class.java)
            failing = null

            settleAs(!decidedAs)

            assertThat(taints).describedAs("decided as synthetic: $decidedAs").hasSize(4).containsOnly(decidedAs)
        }
    }

    private fun settleAs(synthetic: Boolean): Loan = runBlocking {
        SyntheticTaintKafkaRail.withTaint(synthetic) { settle() }
    }

    @Test
    fun `while an exit is open every other step is a conflict that names it`() {
        failing = "settle-${quote.id}-principal"
        assertThatThrownBy { settle() }.isInstanceOf(LoanExitIncompleteException::class.java)
        val assessment = ForbearanceAssessment("all options", "none", "long enough rationale")
        val steps = listOf<(LoanId) -> Uni<*>>(
            { service.requestSettlementQuote(it, "x") },
            { service.withdraw(it, "x") },
            { service.markDelinquent(it, "x") },
            { service.markDefaulted(it, "x") },
            { service.recordForbearance(it, assessment, "x") },
            { service.proposeTermination(it, "DEFAULT_DPD", "x") },
            { service.decideTermination(it, true, "x") },
            { service.accelerate(it, "x") },
        )

        steps.forEach { step ->
            val refusal = catchThrowable { step(loan.id).await().indefinitely() }
            assertThat((refusal as LoanRepaymentRefusedException).code).isEqualTo("SETTLEMENT_IN_PROGRESS")
            assertThat(terminationRefusal(refusal).status).isEqualTo(409)
        }
        assertThat(loan.status).isEqualTo(LoanStatus.SETTLEMENT_QUOTED)
        assertThat(receipts.exits.getValue(loan.id).kind).isEqualTo(LoanExitKind.SETTLEMENT)
    }

    @Test
    fun `an unfinished exit answers 503 without the cause, any other refusal stays 422`() {
        failing = "settle-${quote.id}-principal"

        val incomplete = terminationRefusal(catchThrowable { settle() })

        assertThat(incomplete.status).isEqualTo(503)
        assertThat(incomplete.entity.toString()).contains("SETTLEMENT_INCOMPLETE").doesNotContain("internal-host")
        val pending = LoanRepaymentRefusedException(LoanRepaymentRefusedException.IN_PROGRESS, "pending")
        assertThat(terminationRefusal(pending).status).isEqualTo(422)
        assertThat(terminationRefusal(IllegalArgumentException("expired")).status).isEqualTo(422)
    }
}
