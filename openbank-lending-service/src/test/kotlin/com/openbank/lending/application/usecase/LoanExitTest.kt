// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccountingDayClosedException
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
import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.it.TestBorrowerCreditPort
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.Settlement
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
    private val borrowerAccounts = TestBorrowerAccountLookupPort()
    private val borrowerCredit = TestBorrowerCreditPort()
    private val service = TerminationService(
        loans, applications, installments, collateral, ledger, events, guard, quotes, clock, provisioning,
    ).also {
        it.repayments = receipts
        it.cash = WithdrawalCashCollector(receipts, borrowerAccounts, borrowerCredit, clock)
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
                "withdraw-interest-cash-${loan.id.value}" to committed.charge.amount,
            ),
        )
    }

    /** Accrual journals the ledger holds, by reference, and whether each attempt arrived as synthetic. */
    private val accrued = linkedMapOf<String, PreparedAccrualPosting>()
    private val accrualTaints = mutableListOf<Boolean>()
    private var refusal: (PreparedAccrualPosting) -> Throwable? = { null }

    /** An accrual the pass began and did not confirm. */
    private fun unfinishedAccrual(interest: String = "120.00"): PreparedAccrualPosting {
        loan = loan.copy(status = LoanStatus.ACTIVE)
        val row = LoanInstallment(
            loanId = loan.id,
            number = 1,
            dueDate = LocalDate.parse("2026-08-09"),
            openingBalance = eur("12000.00"),
            principal = eur("946.19"),
            interest = eur(interest),
            payment = eur("946.19") + eur(interest),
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
        every { ledger.redateAccrual(any(), any()) } answers {
            firstArg<PreparedAccrualPosting>().copy(accountingDate = secondArg())
        }
        every { ledger.postPreparedAccrual(any()) } answers {
            val posting = firstArg<PreparedAccrualPosting>()
            accrualTaints += SyntheticTaintKafkaRail.currentlyTainted()
            val refused = refusal(posting)
            if (refused != null) {
                Uni.createFrom().failure(refused)
            } else {
                val journal = accrued.getOrPut(posting.reference) { posting }
                Uni.createFrom().item(
                    AccrualPostingReceipt(UUID.randomUUID(), journal.transactionId, journal.accountingDate),
                )
            }
        }
        return sent
    }

    /** The ledger refuses the accrual, so the withdrawal stays open; it is finished after the window closed. */
    private fun withdrawalOutlivesARefusedAccrual(retry: () -> Loan) {
        val sent = unfinishedAccrual()
        refusal = { IllegalStateException("no answer from internal-host") }

        val incomplete = terminationRefusal(catchThrowable { withdraw() })

        assertThat(incomplete.status).isEqualTo(503)
        assertThat(incomplete.entity.toString()).contains("WITHDRAWAL_INCOMPLETE").doesNotContain("internal-host")
        val committed = receipts.exits.getValue(loan.id)
        assertThat(committed.principal.amount).isEqualTo(eur("12000.00"))
        // The nine days drawn earned less than the 120.00 the accrual recognizes.
        assertThat(committed.charge.amount).isEqualTo(eur("0.00"))
        assertThat(committed.completedAt).isNull()
        assertThat(booked).describedAs("nothing of the exit before the accrual is finished").isEmpty()
        assertThat(loan.status).isEqualTo(LoanStatus.ACTIVE)
        refusal = { null }
        clock.now += Duration.ofDays(30)

        assertThat(retry().status).isEqualTo(LoanStatus.UNWOUND)

        assertThat(amounts()).isEqualTo(mapOf("withdraw-${loan.id.value}" to eur("12000.00")))
        assertThat(accrued.values).containsExactly(sent)
        assertThat(accruals.intents.values.single().completed).isTrue()
    }

    @Test
    fun `a withdrawal is recorded while the ledger refuses a begun accrual and a repeated request finishes both`() =
        withdrawalOutlivesARefusedAccrual { withdraw() }

    @Test
    fun `a withdrawal is recorded while the ledger refuses a begun accrual and the recovery finishes both`() =
        withdrawalOutlivesARefusedAccrual {
            service.resume(receipts.exits.getValue(loan.id)).await().indefinitely()
        }

    @Test
    fun `an accrual posted but not marked is finished as real and the withdrawal keeps its caller's origin`() {
        val sent = unfinishedAccrual()
        accrued[sent.reference] = sent

        val withdrawn = runBlocking { SyntheticTaintKafkaRail.withTaint(true) { withdraw() } }

        assertThat(withdrawn.status).isEqualTo(LoanStatus.UNWOUND)
        assertThat(amounts()).isEqualTo(mapOf("withdraw-${loan.id.value}" to eur("12000.00")))
        assertThat(accrued.values).containsExactly(sent)
        assertThat(accruals.intents.values.single().completed).isTrue()
        assertThat(accrualTaints).containsExactly(false)
        assertThat(taints).containsExactly(true)
        assertThat(receipts.exits.getValue(loan.id).synthetic).isTrue()
    }

    @Test
    fun `a withdrawal charges only the drawn interest a begun accrual does not cover`() {
        unfinishedAccrual(interest = "10.00")

        withdraw()

        // 12 000.00 at 12 % for nine days.
        val drawn = Settlement.withdrawalInterest(
            eur("12000.00"),
            loan.nominalAnnualRate,
            LocalDate.parse("2026-08-01"),
            LocalDate.parse("2026-08-10"),
        )
        assertThat(drawn).isGreaterThan(eur("10.00"))
        assertThat(amounts()).containsEntry("withdraw-interest-${loan.id.value}", drawn - eur("10.00"))
        assertThat(accrued).hasSize(1)
    }

    @Test
    fun `an open withdrawal moves an accrual of a closed accounting day into the open one`() {
        val sent = unfinishedAccrual()
        clock.now += Duration.ofDays(1)
        val openDay = LocalDate.parse("2026-08-11")
        refusal = { posting ->
            AccountingDayClosedException(IllegalStateException("409")).takeIf { posting.accountingDate < openDay }
        }

        assertThat(withdraw().status).isEqualTo(LoanStatus.UNWOUND)

        assertThat(accrued.values).containsExactly(sent.copy(accountingDate = openDay))
        assertThat(amounts()).isEqualTo(mapOf("withdraw-${loan.id.value}" to eur("12000.00")))
        assertThat(accruals.intents.values.single().completed).isTrue()
    }

    /** A begun accrual on a quoted loan: unfinishedAccrual leaves the loan ACTIVE. */
    private fun unfinishedQuotedAccrual(interest: String = "120.00"): PreparedAccrualPosting {
        val sent = unfinishedAccrual(interest)
        loan = loan.copy(status = LoanStatus.SETTLEMENT_QUOTED)
        return sent
    }

    @Test
    fun `a settlement finishes a begun accrual before it posts the quoted amounts`() {
        val sent = unfinishedQuotedAccrual()

        assertThat(settle().status).isEqualTo(LoanStatus.CLOSED)

        assertThat(accrued.values).containsExactly(sent)
        assertThat(accruals.intents.values.single().completed).isTrue()
        assertThat(accrualTaints).containsExactly(false)
        assertThat(amounts()).isEqualTo(
            mapOf(
                "settle-${quote.id}-principal" to eur("12000.00"),
                "settle-${quote.id}-compensation" to eur("120.00"),
            ),
        )
    }

    @Test
    fun `a settlement stays open while the ledger refuses a begun accrual and a retry finishes both`() {
        val sent = unfinishedQuotedAccrual()
        refusal = { IllegalStateException("no answer from internal-host") }

        val incomplete = terminationRefusal(catchThrowable { settle() })

        assertThat(incomplete.status).isEqualTo(503)
        assertThat(incomplete.entity.toString()).contains("SETTLEMENT_INCOMPLETE").doesNotContain("internal-host")
        assertThat(loan.status).isEqualTo(LoanStatus.SETTLEMENT_QUOTED)
        assertThat(receipts.exits.getValue(loan.id).completedAt).isNull()
        assertThat(booked).describedAs("nothing of the exit before the accrual is finished").isEmpty()
        refusal = { null }

        assertThat(settle().status).isEqualTo(LoanStatus.CLOSED)

        assertThat(accrued.values).containsExactly(sent)
        assertThat(accruals.intents.values.single().completed).isTrue()
        assertThat(amounts()).containsKeys("settle-${quote.id}-principal", "settle-${quote.id}-compensation")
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
