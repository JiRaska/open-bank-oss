// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerBackfillRequestRepository
import com.openbank.lending.application.port.out.LedgerBackfillVoidRequestRepository
import com.openbank.lending.application.port.out.LedgerPostResult
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanExit
import com.openbank.lending.domain.model.LoanExitKind
import com.openbank.lending.domain.model.LoanExitPart
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.RepaymentAllocation
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.infrastructure.persistence.entity.LedgerBackfillRequestEntity
import com.openbank.lending.infrastructure.persistence.entity.LedgerBackfillVoidRequestEntity
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.governance.ProposalState
import com.openbank.libs.lending.AmortizationMethod
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** What a repayment arriving between the void's unlocked plan and its last step may and may not do. */
class LedgerBackfillVoidServiceTest {
    private val clock = Clock.fixed(Instant.parse("2026-03-10T10:00:00Z"), ZoneOffset.UTC)
    private val today = LocalDate.parse("2026-03-10")
    private val at = OffsetDateTime.parse("2026-01-01T00:00:00Z")

    private fun eur(v: String) = Money.of(v, "EUR")

    private var loan = Loan(
        applicationId = LoanApplicationId.random(), partyId = UUID.randomUUID(), principal = eur("100.00"),
        nominalAnnualRate = BigDecimal("0.12"), termPeriods = 1, periodsPerYear = 12,
        method = AmortizationMethod.ANNUITY, firstDueDate = LocalDate.parse("2026-02-01"),
        status = LoanStatus.ACTIVE, disbursedAt = at, createdAt = at,
    )
    private var row = LoanInstallment(
        loanId = loan.id,
        number = 1,
        dueDate = loan.firstDueDate,
        openingBalance = eur("100.00"),
        principal = eur("100.00"),
        interest = eur("1.00"),
        payment = eur("101.00"),
        closingBalance = eur("0.00"),
    )
    private val other = loan.copy(id = LoanId.random())
    private var others = emptyList<Loan>()
    private val plan = LedgerBackfillPlanner.plan(
        today,
        listOf(Triple(loan, listOf(row), emptyList())),
        LedgerBackfillService.BUSINESS_ZONE,
    )
    private val source = LedgerBackfillRequestEntity().apply {
        state = ProposalState.EXECUTED
        cutoverDate = today
        lastResult = """{"disbursedBefore":"2026-03-01"}"""
    }
    private val request = LedgerBackfillVoidRequestEntity().apply {
        sourceRequestId = source.id
        state = ProposalState.APPROVED
        voidDate = today
        planHash = plan.planHash
    }
    private val repayments = InMemoryLoanRepayments()
    private val posted = mutableListOf<String>()
    private var duringPosting: () -> Unit = {}

    /** Runs between the void's unlocked plan and its first locked step. */
    private var afterPlan: () -> Unit = {}

    private var accrualUnfinished = false
    private var legFails = false

    private val installments = mockk<InstallmentRepository>()
    private val provisioning = mockk<ProvisioningRepository>()
    private val accruals = mockk<AccrualProgressPort>()
    private val ledger = mockk<LedgerPostingPort>()
    private val backfills = mockk<LedgerBackfillRequestRepository>()
    private val voids = mockk<LedgerBackfillVoidRequestRepository>()
    private val loans = mockk<LoanRepository>()
    private val events = mockk<LoanEventEmitter>()
    private val book = LedgerBackfillBookReader(loans, installments, provisioning, repayments, accruals)
    private val service = LedgerBackfillVoidService(book, ledger, backfills, voids, loans, repayments, events, clock)

    @BeforeEach
    fun stub() {
        every { loans.findRecent(any()) } answers { Uni.createFrom().item(listOf(loan) + others) }
        every { installments.findByLoans(any()) } answers {
            Uni.createFrom().item(listOf(row) + others.map { row.copy(loanId = it.id) })
        }
        every { installments.findByLoan(any()) } answers { Uni.createFrom().item(listOf(row)) }
        every { provisioning.findLatestByLoan(any()) } returns Uni.createFrom().nullItem()
        every { accruals.hasUnfinished(any()) } answers { Uni.createFrom().item(accrualUnfinished) }
        every { backfills.findById(any()) } returns Uni.createFrom().item(source)
        every { voids.findById(any()) } returns Uni.createFrom().item(request)
        every { voids.claimExecution(any(), any(), any(), any()) } answers {
            afterPlan()
            Uni.createFrom().item(1)
        }
        every { voids.recordExecution(any(), any(), any(), any()) } returns Uni.createFrom().item(1)
        every { events.emit(any<LendingOutboxMessage>()) } returns Uni.createFrom().item(Unit)
        every { loans.withLocked<Any>(any(), any()) } answers {
            secondArg<(Loan?) -> Uni<Any>>()(loan.takeIf { it.id == firstArg<LoanId>() })
        }
        every { loans.update(any()) } answers {
            loan = firstArg()
            Uni.createFrom().item(loan)
        }
        every { ledger.postReportingReplay(any()) } answers {
            if (legFails) {
                Uni.createFrom().failure(IllegalStateException("no answer"))
            } else {
                posted += firstArg<LedgerPosting>().reference
                duringPosting()
                Uni.createFrom().item(LedgerPostResult.POSTED)
            }
        }
    }

    private fun execute() = service.execute(request.id, true, "executor").await().indefinitely()

    private fun pendingRepayment() = LoanRepayment(
        id = UUID.randomUUID(), loanId = loan.id, source = RepaymentSource.AMOUNT, idempotencyKey = "k",
        amount = eur("10.00"), allocationOrder = RepaymentAllocation.DEFAULT_ORDER, lines = emptyList(),
        debitReference = "debit", businessDate = today, requestedBy = "officer", requestedAt = at,
    )

    @Test
    fun `an untouched loan is voided and closed to repayments before its first leg`() {
        var closedAtFirstLeg: Boolean? = null
        duringPosting = {
            closedAtFirstLeg = closedAtFirstLeg ?: repayments.isVoidStarted(loan.id).await().indefinitely()
        }

        assertThat(execute().complete).isTrue()

        assertThat(closedAtFirstLeg).isTrue()
        assertThat(posted.filter { it.startsWith("void:") }).hasSize(plan.legs.size)
        assertThat(loan.status).isEqualTo(LoanStatus.UNWOUND)
    }

    @Test
    fun `a pending repayment that arrived after the plan stops the void before any leg`() {
        afterPlan = { repayments.create(pendingRepayment()).await().indefinitely() }

        val execution = execute()

        assertThat(execution.complete).isFalse()
        assertThat(execution.loans.single().status).isEqualTo(LedgerBackfillVoidService.FAILED)
        assertThat(posted).isEmpty()
        assertThat(loan.status).isEqualTo(LoanStatus.ACTIVE)
        assertThat(repayments.isVoidStarted(loan.id).await().indefinitely()).isFalse()
    }

    @Test
    fun `a completed repayment that arrived after the plan stops the void as well`() {
        val repayment = pendingRepayment()
        afterPlan = {
            repayments.create(repayment).flatMap { repayments.complete(repayment.id, at) }.await().indefinitely()
        }

        assertThat(execute().complete).isFalse()

        assertThat(posted).isEmpty()
    }

    @Test
    fun `the last step checks again and does not unwind a loan with a repayment`() {
        duringPosting = {
            if (repayments.rows.isEmpty()) repayments.create(pendingRepayment()).await().indefinitely()
        }

        assertThat(execute().complete).isFalse()

        assertThat(loan.status).isEqualTo(LoanStatus.ACTIVE)
    }

    @Test
    fun `interest accrued after the plan stops the void before any leg and leaves no mark`() {
        afterPlan = { row = row.copy(interestAccrued = true, accruedAt = at) }

        assertThat(execute().complete).isFalse()

        assertThat(posted).isEmpty()
        assertThat(repayments.isVoidStarted(loan.id).await().indefinitely()).isFalse()
    }

    @Test
    fun `an open withdrawal stops the void before any leg and leaves no mark`() {
        val nothing = LoanExitPart(eur("0.00"), "none")
        repayments.startExit(
            LoanExit(loan.id, LoanExitKind.WITHDRAWAL, null, nothing, nothing, at.toLocalDate(), "customer", at),
        ).await().indefinitely()

        assertThat(execute().complete).isFalse()

        assertThat(posted).isEmpty()
        assertThat(repayments.isVoidStarted(loan.id).await().indefinitely()).isFalse()
    }

    @Test
    fun `an accrual without a receipt stops the void as well, because its journal may exist`() {
        accrualUnfinished = true

        assertThat(execute().complete).isFalse()

        assertThat(posted).isEmpty()
        assertThat(repayments.isVoidStarted(loan.id).await().indefinitely()).isFalse()
    }

    @Test
    fun `the last step compares the legs again`() {
        duringPosting = { row = row.copy(interestAccrued = true, accruedAt = at) }

        assertThat(execute().complete).isFalse()

        assertThat(loan.status).isEqualTo(LoanStatus.ACTIVE)
    }

    @Test
    fun `a void that failed half way is finished by running it again`() {
        legFails = true
        assertThat(execute().complete).isFalse()
        assertThat(repayments.isVoidStarted(loan.id).await().indefinitely()).isTrue()
        legFails = false

        assertThat(execute().complete).isTrue()

        assertThat(loan.status).isEqualTo(LoanStatus.UNWOUND)
    }

    @Test
    fun `a loan left half way can still be voided after another loan stopped being voidable`() {
        legFails = true
        execute()
        others = listOf(other)
        repayments.create(pendingRepayment().copy(loanId = other.id)).await().indefinitely()

        val resumed = service.dryRun(source.id).await().indefinitely()

        assertThat(resumed.executable).isTrue()
        assertThat(resumed.loans.map { it.loanId }).containsExactly(loan.id.value.toString())
    }

    @Test
    fun `without a loan left half way, one that is not voidable still refuses the whole plan`() {
        others = listOf(other)
        repayments.create(pendingRepayment().copy(loanId = other.id)).await().indefinitely()

        assertThat(service.dryRun(source.id).await().indefinitely().executable).isFalse()
    }
}
