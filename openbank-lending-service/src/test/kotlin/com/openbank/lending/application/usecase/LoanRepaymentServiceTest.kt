// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccountingDayClosedException
import com.openbank.lending.application.port.out.AccrualIntent
import com.openbank.lending.application.port.out.AccrualPostingReceipt
import com.openbank.lending.application.port.out.BorrowerAccountLookupPort
import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.BorrowerDebitOutcome
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.application.port.out.PreparedAccrualPosting
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.lending.shadow.InMemoryShadowQueue
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.product.ir.RepaymentComponent
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** The repayment steps, their references and their recovery, over in-memory state. */
class LoanRepaymentServiceTest {
    private class MovableClock(var now: Instant) : Clock() {
        var afterRead: Instant? = null
        override fun instant(): Instant = now.also { afterRead?.let { next -> now = next } }
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }

    private data class Debit(val reference: String, val account: UUID, val amount: Money, val valueDate: LocalDate)

    private fun eur(v: String) = Money.of(v, "EUR")

    private val clock = MovableClock(Instant.parse("2026-03-10T10:00:00Z"))
    private val account = UUID.randomUUID()
    private var loan = Loan(
        applicationId = LoanApplicationId.random(),
        partyId = UUID.randomUUID(),
        principal = eur("300.00"),
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 3,
        periodsPerYear = 12,
        method = AmortizationMethod.ANNUITY,
        firstDueDate = LocalDate.parse("2026-02-01"),
        status = LoanStatus.ACTIVE,
        disbursedAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
        createdAt = OffsetDateTime.parse("2026-01-01T00:00:00Z"),
    )
    private val loanId: LoanId get() = loan.id
    private var schedule = listOf(row(1, "300.00", accrued = true), row(2, "200.00"), row(3, "100.00"))

    private val receipts = InMemoryLoanRepayments()
    private val debits = mutableListOf<Debit>()
    private val posted = mutableListOf<LedgerPosting>()
    private val accrued = mutableListOf<String>()
    private val messages = mutableListOf<LendingOutboxMessage>()
    private val failPosting = mutableSetOf<String>()
    private val accrualDays = mutableListOf<LocalDate>()
    private val closedDays = mutableSetOf<LocalDate>()
    private var accrualUnanswered = false
    private var debitAnswer: () -> Uni<BorrowerDebitOutcome> =
        { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }

    private val loans = mockk<LoanRepository>()
    private val installments = mockk<InstallmentRepository>()
    private val ledger = mockk<LedgerPostingPort>()
    private val accounts = mockk<BorrowerAccountLookupPort>()
    private val credit = mockk<BorrowerCreditPort>()
    private val events = mockk<LoanEventEmitter>()
    private val provisioning = mockk<ProvisioningRepository>()

    private val accrual = InMemoryAccrualProgress { id ->
        schedule = schedule.map { if (it.id == id) it.copy(interestAccrued = true) else it }
    }

    private val shadow = InMemoryShadowQueue()

    private val service =
        LoanRepaymentService(
            loans, installments, receipts, accrual, ledger, accounts, credit, events, provisioning, clock,
            RepaymentShadowCapture(shadow, SimpleMeterRegistry()),
        )

    private fun row(number: Int, opening: String, accrued: Boolean = false) = LoanInstallment(
        id = UUID(1, number.toLong()), loanId = loan.id, number = number,
        dueDate = LocalDate.parse("2026-01-01").plusMonths(number.toLong()),
        openingBalance = eur(opening), principal = eur("100.00"), interest = eur("3.00"), payment = eur("103.00"),
        closingBalance = eur(opening) - eur("100.00"), interestAccrued = accrued,
    )

    @BeforeEach
    fun stub() {
        every { loans.findById(any()) } answers { Uni.createFrom().item(loan.takeIf { it.id == firstArg<LoanId>() }) }
        every { loans.withLocked<Any>(any(), any()) } answers {
            loans.findById(firstArg()).flatMap(secondArg<(Loan?) -> Uni<Any>>())
        }
        every { loans.update(any()) } answers {
            loan = firstArg()
            Uni.createFrom().item(loan)
        }
        every { installments.findByLoan(any()) } answers { Uni.createFrom().item(schedule) }
        every { installments.recordSettlement(any()) } answers {
            val settled = firstArg<LoanInstallment>()
            val open = schedule.any { it.id == settled.id && !it.paid }
            if (open) schedule = schedule.map { if (it.id == settled.id) settled else it }
            Uni.createFrom().item(if (open) 1 else 0)
        }
        every { accounts.findCurrentAccount(any(), any()) } returns Uni.createFrom().item(account)
        every { credit.debitOn(any(), any(), any(), any(), any()) } answers {
            debits += Debit(firstArg(), secondArg(), thirdArg(), lastArg())
            debitAnswer()
        }
        every { ledger.post(any()) } answers {
            val posting = firstArg<LedgerPosting>()
            if (failPosting.remove(posting.reference.substringAfterLast(':'))) {
                Uni.createFrom().failure(IllegalStateException("ledger down"))
            } else {
                posted += posting
                Uni.createFrom().item(Unit)
            }
        }
        every { ledger.prepareAccrual(any()) } answers {
            val p = firstArg<LedgerPosting>()
            PreparedAccrualPosting(p.reference, UUID.randomUUID(), p.accountingDate!!, "{}")
        }
        every { ledger.redateAccrual(any(), any()) } answers {
            firstArg<PreparedAccrualPosting>().copy(accountingDate = secondArg())
        }
        every { ledger.postPreparedAccrual(any()) } answers {
            val p = firstArg<PreparedAccrualPosting>()
            when {
                accrualUnanswered -> Uni.createFrom().failure(IllegalStateException("no answer"))
                p.accountingDate in closedDays ->
                    Uni.createFrom().failure(AccountingDayClosedException(IllegalStateException("409")))
                else -> {
                    accrued += p.reference
                    accrualDays += p.accountingDate
                    Uni.createFrom().item(AccrualPostingReceipt(UUID.randomUUID(), p.transactionId, p.accountingDate))
                }
            }
        }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            messages += firstArg<LendingOutboxMessage>()
            Uni.createFrom().item(Unit)
        }
        every { provisioning.findLatestByLoan(any()) } returns Uni.createFrom().nullItem()
    }

    private fun repay(amount: String, key: String = "key-1") =
        service.repay(loanId, eur(amount), key, "officer").await().indefinitely()

    private fun repayRow(number: Int) =
        service.repayInstallment(loanId, UUID(1, number.toLong()), "officer").await().indefinitely()

    private fun refusalOf(call: () -> Unit): String? =
        (runCatching(call).exceptionOrNull() as? LoanRepaymentRefusedException)?.code

    @Test
    fun `interest is accrued in full first and then only settled against the receivable`() {
        val receipt = repay("7.50")

        assertThat(accrued).containsExactly("loan:${loanId.value}:inst:2:accrual")
        assertThat(posted.map { it.kind to it.amount }).containsExactly(
            PostingKind.INTEREST_SETTLEMENT to eur("3.00"),
            PostingKind.INTEREST_SETTLEMENT to eur("3.00"),
            PostingKind.PRINCIPAL_REPAYMENT to eur("1.50"),
        )
        assertThat(receipt.replayed).isFalse()
        assertThat(receipt.repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
        assertThat(schedule.map { it.settledPrincipal }).containsExactly(eur("1.50"), eur("0.00"), eur("0.00"))
        assertThat(schedule.map { it.settledInterest }).containsExactly(eur("3.00"), eur("3.00"), eur("0.00"))
        assertThat(schedule.none { it.paid }).isTrue()
        assertThat(messages).isEmpty()
    }

    @Test
    fun `the pinned order is used and what it leaves out is refused`() {
        loan = loan.copy(allocationOrder = listOf(RepaymentComponent.PRINCIPAL))

        assertThat(refusalOf { repay("200.01") }).isEqualTo(LoanRepaymentRefusedException.EXCEEDS_DUE)
        assertThat(receipts.rows).isEmpty()
        repay("100.00")

        assertThat(posted.map { it.kind }).containsExactly(PostingKind.PRINCIPAL_REPAYMENT)
        assertThat(accrued).isEmpty()
    }

    @Test
    fun `more than is due is refused before anything is written, debited or posted`() {
        assertThat(refusalOf { repay("206.01") }).isEqualTo(LoanRepaymentRefusedException.EXCEEDS_DUE)

        assertThat(receipts.rows).isEmpty()
        assertThat(debits).isEmpty()
        assertThat(posted).isEmpty()
    }

    @Test
    fun `the same key replays the receipt and refuses another amount`() {
        val first = repay("50.00")
        val again = repay("50.00")

        assertThat(again.replayed).isTrue()
        assertThat(again.repayment).isEqualTo(first.repayment)
        assertThat(debits).hasSize(1)
        assertThatThrownBy { repay("50.01") }.isInstanceOf(IdempotencyKeyReusedException::class.java)
    }

    @Test
    fun `a retry after a ledger failure replays the committed split on a later day`() {
        failPosting += "principal"
        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)
        assertThat(schedule.none { it.isPartlySettled() }).isTrue()
        val committed = receipts.rows.values.single()

        // Installment 3 is due by now. A split decided again would pay its interest too.
        clock.now = Instant.parse("2026-04-10T10:00:00Z")
        val receipt = repay("50.00")

        assertThat(receipt.replayed).isFalse()
        assertThat(receipt.repayment.lines).isEqualTo(committed.lines)
        assertThat(debits.map { it.reference }.toSet()).hasSize(1)
        assertThat(debits.map { it.valueDate }.toSet()).containsExactly(LocalDate.parse("2026-03-10"))
        assertThat(posted.groupBy { it.reference }.values.map { same -> same.map { it.amount }.toSet().size })
            .containsOnly(1)
        assertThat(schedule.first().settledPrincipal).isEqualTo(eur("44.00"))
    }

    @Test
    fun `each decision is captured once for the shadow, a replay not again`() {
        repay("50.00")
        repay("50.00")
        refusalOf { repay("500.00", "key-2") }
        repayRow(1)

        assertThat(shadow.captured.map { it.source to (it.repaymentId != null) }).containsExactly(
            RepaymentSource.AMOUNT to true,
            RepaymentSource.AMOUNT to false,
            RepaymentSource.INSTALLMENT to true,
        )
        assertThat(
            shadow.captured.map {
                it.due.principal.toPlainString()
            },
        ).containsExactly("200.00", "156.00", "156.00")
    }

    @Test
    fun `a refusal just before midnight keeps the due amounts of the decision day`() {
        // The third installment becomes due at midnight in Prague.
        clock.now = Instant.parse("2026-03-31T21:59:59Z")
        clock.afterRead = Instant.parse("2026-03-31T22:00:00Z")

        assertThat(refusalOf { repay("206.01") }).isEqualTo(LoanRepaymentRefusedException.EXCEEDS_DUE)

        val input = shadow.captured.single()
        assertThat(input.businessDate).isEqualTo(LocalDate.parse("2026-03-31"))
        assertThat(input.due.principal).isEqualByComparingTo("200.00")
    }

    @Test
    fun `a refusal reaches the caller when its capture fails`() {
        shadow.failure = IllegalStateException("no database")

        assertThat(refusalOf { repay("206.01") }).isEqualTo(LoanRepaymentRefusedException.EXCEEDS_DUE)
    }

    @Test
    fun `an unfinished repayment blocks another one but not its own retry`() {
        debitAnswer = { Uni.createFrom().failure(IllegalStateException("no answer")) }
        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)

        assertThat(refusalOf { repay("50.00", "key-2") }).isEqualTo(LoanRepaymentRefusedException.IN_PROGRESS)
        assertThat(refusalOf { repayRow(1) }).isEqualTo(LoanRepaymentRefusedException.IN_PROGRESS)

        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }
        assertThat(repay("50.00").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
    }

    @Test
    fun `a refused debit frees what was due and stays refused for its key`() {
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REFUSED) }
        assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.DEBIT_REFUSED)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }

        assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.DEBIT_REFUSED)
        assertThat(debits).hasSize(1)
        assertThat(posted).isEmpty()
        assertThat(repay("206.00", "key-2").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
        assertThat(debits.map { it.reference }.toSet()).hasSize(2)
    }

    @Test
    fun `a borrower without a current account is refused before any debit`() {
        every { accounts.findCurrentAccount(any(), any()) } returns Uni.createFrom().nullItem()

        assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.NO_DEBIT_ACCOUNT)
        assertThatThrownBy { repayRow(1) }.hasMessageContaining("no active CURRENT account")
        assertThat(debits).isEmpty()
        assertThat(posted).isEmpty()
    }

    @Test
    fun `a retry debits the account bound by the first attempt`() {
        debitAnswer = { Uni.createFrom().failure(IllegalStateException("no answer")) }
        runCatching { repay("50.00") }
        every { accounts.findCurrentAccount(any(), any()) } returns Uni.createFrom().item(UUID.randomUUID())
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }

        repay("50.00")

        assertThat(debits.map { it.account }).containsExactly(account, account)
    }

    @Test
    fun `a loan that is off the book takes no repayment`() {
        listOf(LoanStatus.CLOSED, LoanStatus.WRITTEN_OFF, LoanStatus.SETTLED, LoanStatus.WITHDRAWN, LoanStatus.UNWOUND)
            .forEach { status ->
                loan = loan.copy(status = status)
                assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.LOAN_NOT_REPAYABLE)
                assertThat(refusalOf { repayRow(1) }).isEqualTo(LoanRepaymentRefusedException.LOAN_NOT_REPAYABLE)
            }
        assertThat(debits).isEmpty()
    }

    @Test
    fun `an unknown loan, a foreign currency and a non-positive amount are the caller's errors`() {
        assertThatThrownBy {
            service.repay(LoanId.random(), eur("1.00"), "k", "officer").await().indefinitely()
        }.isInstanceOf(NoSuchElementException::class.java)
        assertThatThrownBy {
            service.repay(loanId, Money.of("1.00", "CZK"), "k", "officer").await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { repay("0.00") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { repay("1.00", "k".repeat(256)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an untouched installment is debited under the repayment's own reference`() {
        val paid = repayRow(3)

        assertThat(paid.paid).isTrue()
        assertThat(debits.single().reference)
            .matches("loan:${loanId.value}:repayment:[0-9a-f-]{36}:debit")
        assertThat(debits.single().amount).isEqualTo(eur("103.00"))
        // Literal on purpose: the ledger already holds references of exactly this shape.
        assertThat(posted.map { it.reference }).containsExactly(
            "loan:LoanId(value=${loanId.value}):inst:3:principal",
            "loan:LoanId(value=${loanId.value}):inst:3:interest",
        )
        assertThat(messages.map { it.eventType }).containsExactly("loan.exposure_fact")
    }

    @Test
    fun `a loan that predates the own-reference rule keeps the earlier debit reference`() {
        loan = loan.copy(keepsEarlierDebitReference = true)

        assertThat(repayRow(3).paid).isTrue()

        assertThat(debits.single().reference).isEqualTo("loan:${loanId.value}:inst:3:repayment-debit")
    }

    @Test
    fun `a partly settled installment is charged only the remainder, under references of its own`() {
        repay("13.00")
        posted.clear()
        debits.clear()

        assertThat(repayRow(1).paid).isTrue()

        assertThat(debits.single().amount).isEqualTo(eur("93.00"))
        assertThat(posted.map { it.kind to it.amount })
            .containsExactly(PostingKind.PRINCIPAL_REPAYMENT to eur("93.00"))
        assertThat(debits.single().reference).doesNotEndWith("inst:1:repayment-debit")
        assertThat(posted.single().reference).doesNotContain("LoanId(")
    }

    @Test
    fun `a refused installment repayment is debited under a new reference next time`() {
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REFUSED) }
        assertThat(refusalOf { repayRow(1) }).isEqualTo(LoanRepaymentRefusedException.DEBIT_REFUSED)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }

        assertThat(repayRow(1).paid).isTrue()

        assertThat(debits.map { it.reference }.toSet()).hasSize(2)
    }

    @Test
    fun `an installment that is paid or not on the loan is refused`() {
        repayRow(1)
        assertThatThrownBy { repayRow(1) }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("already paid")
        assertThatThrownBy { repayRow(9) }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Installment not found")
    }

    @Test
    fun `the last cent closes the loan and each installment is reported repaid once`() {
        clock.now = Instant.parse("2026-04-10T10:00:00Z")
        repay("308.99")
        assertThat(loan.status).isEqualTo(LoanStatus.ACTIVE)

        repay("0.01", "key-2")

        assertThat(loan.status).isEqualTo(LoanStatus.CLOSED)
        assertThat(schedule.all { it.paid }).isTrue()
        assertThat(messages.filter { it.eventType == "loan.exposure_fact" }).hasSize(3)
        assertThat(posted.fold(eur("0.00")) { sum, p -> sum + p.amount }).isEqualTo(eur("309.00"))
    }

    @Test
    fun `the only debit request being rejected closes the repayment and frees the loan`() {
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REJECTED) }

        assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.DEBIT_REFUSED)

        assertThat(receipts.rows.values.single().status).isEqualTo(RepaymentStatus.REFUSED)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }
        assertThat(repay("50.00", "key-2").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
    }

    @Test
    fun `a rejection after an unanswered request is not a refusal, because that one may have landed`() {
        debitAnswer = { Uni.createFrom().failure(IllegalStateException("timeout")) }
        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REJECTED) }

        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)

        assertThat(receipts.rows.values.single().status).isEqualTo(RepaymentStatus.PENDING)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }
        assertThat(repay("50.00").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
        assertThat(debits.map { it.reference }.toSet()).hasSize(1)
    }

    @Test
    fun `a confirmed debit is never asked for again and only goes forward`() {
        failPosting += "interest"
        runCatching { repay("50.00") }
        // Would refuse the repayment if it were asked.
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REFUSED) }

        assertThat(repay("50.00").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)

        assertThat(debits).hasSize(1)
    }

    @Test
    fun `a loan that left the book after the debit keeps the repayment open and gets no posting`() {
        debitAnswer = {
            loan = loan.copy(status = LoanStatus.UNWOUND)
            Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED)
        }

        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)

        val kept = receipts.rows.values.single()
        assertThat(kept.status).isEqualTo(RepaymentStatus.PENDING)
        assertThat(kept.debitConfirmedAt).isNotNull()
        assertThat(posted).isEmpty()
        assertThat(schedule.none { it.isPartlySettled() }).isTrue()
    }

    @Test
    fun `a loan that left the book while the split was posted is not settled`() {
        every { ledger.post(any()) } answers {
            posted += firstArg<LedgerPosting>()
            loan = loan.copy(status = LoanStatus.UNWOUND)
            Uni.createFrom().item(Unit)
        }

        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)

        assertThat(receipts.rows.values.single().status).isEqualTo(RepaymentStatus.PENDING)
        assertThat(loan.status).isEqualTo(LoanStatus.UNWOUND)
        assertThat(schedule.none { it.isPartlySettled() }).isTrue()
    }

    @Test
    fun `no repayment starts on a loan that is being voided`() {
        receipts.startVoid(loanId, UUID.randomUUID(), OffsetDateTime.now(clock)).await().indefinitely()

        assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.LOAN_NOT_REPAYABLE)
        assertThat(refusalOf { repayRow(1) }).isEqualTo(LoanRepaymentRefusedException.LOAN_NOT_REPAYABLE)
        assertThat(debits).isEmpty()
    }

    @Test
    fun `the failure of another service is the cause and never the message`() {
        debitAnswer = { Uni.createFrom().failure(IllegalStateException("secret-host refused")) }

        val failure = runCatching { repay("50.00") }.exceptionOrNull()

        assertThat(failure).isInstanceOf(LoanRepaymentIncompleteException::class.java)
            .hasMessage(LoanRepaymentIncompleteException.MESSAGE).hasRootCauseMessage("secret-host refused")
    }

    /** The bank day of the clock ends: the ledger refuses it from now on, for good. */
    private fun closeTheDay() {
        closedDays += LocalDate.parse("2026-03-10")
        clock.now = Instant.parse("2026-03-11T08:00:00Z")
    }

    @Test
    fun `no money is taken while due interest is not accrued, and a closed day does not stop the retry`() {
        accrualUnanswered = true
        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)
        assertThat(debits).isEmpty()

        accrualUnanswered = false
        closeTheDay()

        assertThat(repay("50.00").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
        assertThat(accrualDays).containsExactly(LocalDate.parse("2026-03-11"))
        assertThat(debits).hasSize(1)
    }

    @Test
    fun `interest that is not due is accrued after the debit and survives the close of its day`() {
        accrualUnanswered = true
        assertThatThrownBy { repayRow(3) }.isInstanceOf(LoanRepaymentIncompleteException::class.java)
        assertThat(debits).hasSize(1)

        accrualUnanswered = false
        closeTheDay()

        assertThat(repayRow(3).paid).isTrue()
        assertThat(accrued).containsExactly("loan:${loanId.value}:inst:3:accrual")
        assertThat(accrualDays).containsExactly(LocalDate.parse("2026-03-11"))
        assertThat(debits).hasSize(1)
    }

    @Test
    fun `a refused debit recognizes no interest that is not due yet`() {
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REFUSED) }

        assertThat(refusalOf { repayRow(3) }).isEqualTo(LoanRepaymentRefusedException.DEBIT_REFUSED)

        assertThat(accrued).isEmpty()
    }

    @Test
    fun `an accrual the nightly pass left unfinished on a closed day does not block the repayment`() {
        val closed = LocalDate.parse("2026-03-01")
        closedDays += closed
        val reference = "loan:${loanId.value}:inst:2:accrual"
        accrual.intents[schedule[1].id] = AccrualIntent(
            schedule[1].id,
            closed,
            PreparedAccrualPosting(reference, UUID.randomUUID(), closed, "{}"),
            false,
        )

        assertThat(repay("50.00").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)

        assertThat(accrued).containsExactly(reference)
        assertThat(accrualDays).containsExactly(LocalDate.parse("2026-03-10"))
        assertThat(accrual.intents.getValue(schedule[1].id).posting!!.firstAccountingDate).isEqualTo(closed)
    }

    @Test
    fun `an accrual the open day refuses is not re-dated and takes no money`() {
        closedDays += LocalDate.parse("2026-03-10")

        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)

        assertThat(debits).isEmpty()
        verify(exactly = 0) { ledger.redateAccrual(any(), any()) }
    }

    @Test
    fun `a loan that is off the book when a retry starts is not debited`() {
        accrualUnanswered = true
        runCatching { repay("50.00") }
        accrualUnanswered = false
        loan = loan.copy(status = LoanStatus.UNWOUND)

        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)

        assertThat(debits).isEmpty()
        assertThat(accrued).isEmpty()
    }

    @Test
    fun `a refusal that comes after an unanswered request closes the repayment and frees the loan`() {
        debitAnswer = { Uni.createFrom().failure(IllegalStateException("timeout")) }
        assertThatThrownBy { repay("50.00") }.isInstanceOf(LoanRepaymentIncompleteException::class.java)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.REFUSED) }

        assertThat(refusalOf { repay("50.00") }).isEqualTo(LoanRepaymentRefusedException.DEBIT_REFUSED)

        assertThat(debits.map { it.reference }.toSet()).hasSize(1)
        debitAnswer = { Uni.createFrom().item(BorrowerDebitOutcome.CONFIRMED) }
        assertThat(repay("50.00", "key-2").repayment.status).isEqualTo(RepaymentStatus.COMPLETED)
    }
}
