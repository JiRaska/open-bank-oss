// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.CollateralRepository
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerPostResult
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LedgerReceipt
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanExit
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.LoanTerminationPolicy
import com.openbank.lending.infrastructure.compliance.CompliancePackGuard
import com.openbank.lending.infrastructure.persistence.entity.SettlementQuoteEntity
import com.openbank.lending.infrastructure.persistence.repository.SettlementQuoteRepository
import com.openbank.lending.it.TestBorrowerAccountLookupPort
import com.openbank.lending.it.TestBorrowerCreditPort
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.compliance.AprDisclosure
import com.openbank.libs.lending.compliance.CompiledCompliancePack
import com.openbank.libs.lending.compliance.CompliancePack
import com.openbank.libs.lending.compliance.CompliancePackCompiler
import com.openbank.libs.lending.compliance.PackProductType
import com.openbank.libs.lending.compliance.TerminationGround
import com.openbank.libs.lending.compliance.TerminationRules
import com.openbank.libs.lending.origination.OriginationState
import com.openbank.libs.product.ir.RepaymentComponent
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Covers ADR-0215: quote/settle, withdrawal, DPD gates, four-eyes termination, acceleration. */
class TerminationServiceTest {

    private val loans = mockk<LoanRepository>()
    private val provisioning = mockk<com.openbank.lending.application.port.out.ProvisioningRepository>()
    private val applications = mockk<LoanApplicationRepository>()
    private val installments = mockk<InstallmentRepository>()
    private val collateral = mockk<CollateralRepository>()
    private val ledger = mockk<LedgerPostingPort>()
    private val events = mockk<LoanEventEmitter>()
    private val guard = mockk<CompliancePackGuard>()
    private val quotes = mockk<SettlementQuoteRepository>()
    private val clock = Clock.fixed(Instant.parse("2026-08-10T10:00:00Z"), ZoneOffset.UTC)

    private val receipts = InMemoryLoanRepayments()
    private val borrowerAccounts = TestBorrowerAccountLookupPort()
    private val borrowerCredit = TestBorrowerCreditPort()
    private val service = TerminationService(
        loans, applications, installments, collateral, ledger, events, guard, quotes, clock,
        provisioning = provisioning,
    ).also {
        it.repayments = receipts
        it.cash = WithdrawalCashCollector(receipts, borrowerAccounts, borrowerCredit, clock)
        it.accruals = InMemoryAccrualProgress {}
        it.meters = SimpleMeterRegistry()
    }

    private val partyId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val applicationId = LoanApplicationId.random()

    private fun eur(v: String) = Money.of(v, "EUR")

    private fun booked() = Uni.createFrom().item(LedgerReceipt(LedgerPostResult.POSTED))

    private fun loan(status: LoanStatus, disbursedAt: OffsetDateTime = OffsetDateTime.parse("2026-08-01T00:00:00Z")) =
        Loan(
            applicationId = applicationId,
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = LocalDate.parse("2026-06-30"),
            status = status,
            disbursedAt = disbursedAt,
            createdAt = OffsetDateTime.parse("2026-08-01T00:00:00Z"),
        )

    private fun czPack(): CompiledCompliancePack = CompliancePackCompiler.compile(
        CompliancePack(
            jurisdiction = "CZ",
            productType = PackProductType.CONSUMER_CREDIT,
            version = 1,
            effectiveFrom = LocalDate.parse("2026-01-01"),
            coolingOffDays = 14,
            aprDisclosure = AprDisclosure("RPSN", "cs-CZ"),
            earlyRepaymentCompensationCap = BigDecimal("0.01"),
            terminationRules = TerminationRules(
                noticePeriodDays = 30,
                permittedGrounds = setOf(TerminationGround.DEFAULT_DPD, TerminationGround.MATERIAL_BREACH),
                defaultDpdThreshold = 90,
            ),
        ),
    )

    private fun stubPack() {
        every { applications.findById(any()) } returns Uni.createFrom().item(
            LoanApplication(
                partyId = partyId,
                requestedAmount = eur("12000.00"),
                nominalAnnualRate = BigDecimal("0.12"),
                termPeriods = 12,
                firstDueDate = LocalDate.parse("2026-06-30"),
                status = OriginationState.DISBURSED,
                proposedBy = "alice",
                createdAt = OffsetDateTime.parse("2026-08-01T00:00:00Z"),
                jurisdiction = "CZ",
                productType = "CONSUMER_CREDIT",
                packVersion = 1,
            ),
        )
        every { guard.resolveOriginationPack("CZ", "CONSUMER_CREDIT") } returns czPack()
    }

    @org.junit.jupiter.api.BeforeEach
    fun defaults() {
        every { loans.withLocked<Any>(any(), any()) } answers {
            loans.findById(firstArg()).flatMap(secondArg<(Loan?) -> Uni<Any>>())
        }
        every { provisioning.findLatestByLoan(any()) } returns Uni.createFrom().nullItem()

        every { events.emit(any<LendingOutboxMessage>()) } returns Uni.createFrom().item(Unit)
        every { loans.update(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { ledger.postForReceipt(any()) } returns booked()
        every { collateral.findByLoan(any()) } returns Uni.createFrom().item(emptyList())
    }

    @Test
    fun `quote on an ACTIVE loan persists a binding quote and moves to SETTLEMENT_QUOTED`() {
        val loan = loan(LoanStatus.ACTIVE)
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(emptyList())
        val quoteSlot = slot<SettlementQuoteEntity>()
        every { quotes.save(capture(quoteSlot)) } answers { Uni.createFrom().item(quoteSlot.captured) }

        val quote = service.requestSettlementQuote(loan.id, "officer-1").await().indefinitely()

        assertThat(quote.outstandingPrincipal).isEqualTo(eur("12000.00"))
        assertThat(quote.compensation).isEqualTo(eur("120.00"))
        assertThat(quote.validUntil).isEqualTo(LocalDate.parse("2026-09-09"))
        assertThat(quoteSlot.captured.total).isEqualByComparingTo(quote.total.amount)
    }

    @Test
    fun `settle against a valid quote posts principal and compensation and closes the loan`() {
        val loan = loan(LoanStatus.SETTLEMENT_QUOTED)
        val quoteEntity = SettlementQuoteEntity().apply {
            id = UUID.randomUUID()
            loanId = loan.id.value
            validUntil = LocalDate.parse("2026-09-09")
            outstandingPrincipal = BigDecimal("12000.00")
            accruedInterest = BigDecimal("0.00")
            compensation = BigDecimal("120.00")
            unappliedCredit = BigDecimal.ZERO
            total = BigDecimal("12120.00")
            currency = "EUR"
        }
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { quotes.findLatestUnsettled(loan.id.value) } returns Uni.createFrom().item(quoteEntity)
        every { quotes.markSettled(any(), any()) } returns Uni.createFrom().item(1)
        val postingSlot = mutableListOf<LedgerPosting>()
        every { ledger.postForReceipt(capture(postingSlot)) } returns booked()
        stubPack()

        val emitted = mutableListOf<LendingOutboxMessage>()
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        val closed = service.settle(loan.id, "officer-2").await().indefinitely()

        assertThat(closed.status).isEqualTo(LoanStatus.CLOSED)
        assertThat(postingSlot.map { it.kind }).containsExactly(
            PostingKind.SETTLEMENT,
            PostingKind.EARLY_REPAYMENT_COMPENSATION,
        )
        assertThat(postingSlot[0].amount).isEqualTo(eur("12000.00"))
        assertThat(postingSlot[1].amount).isEqualTo(eur("120.00"))
        assertExposureEnd(emitted, LoanStatus.CLOSED)
    }

    @Test
    fun `paid interest is credited to the quote only up to the interest it asks for`() {
        val loan = loan(LoanStatus.ACTIVE)
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        val row = com.openbank.lending.domain.model.LoanInstallment(
            loanId = loan.id, number = 1, dueDate = loan.firstDueDate, openingBalance = eur("12000.00"),
            principal = eur("946.19"), interest = eur("5000.00"), payment = eur("5946.19"),
            closingBalance = eur("11053.81"), settledPrincipal = eur("100.00"), settledInterest = eur("5000.00"),
        )
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(listOf(row))
        val saved = slot<SettlementQuoteEntity>()
        every { quotes.save(capture(saved)) } answers { Uni.createFrom().item(saved.captured) }

        val quote = service.requestSettlementQuote(loan.id, "officer-1").await().indefinitely()

        assertThat(quote.accruedInterest.isPositive()).isTrue()
        assertThat(quote.total - quote.compensation).isEqualTo(eur("11900.00"))
        assertThat(saved.captured.unappliedCreditInterest).isEqualByComparingTo(quote.accruedInterest.amount)
    }

    private fun quoteAfterRepaying(settledPrincipal: String): com.openbank.libs.lending.SettlementQuote {
        val loan = loan(LoanStatus.ACTIVE).copy(principal = eur("10000.00"))
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        val row = com.openbank.lending.domain.model.LoanInstallment(
            loanId = loan.id, number = 1, dueDate = loan.firstDueDate, openingBalance = eur("10000.00"),
            principal = eur("900.00"), interest = eur("100.00"), payment = eur("1000.00"),
            closingBalance = eur("9100.00"), settledPrincipal = eur(settledPrincipal),
        )
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(listOf(row))
        val saved = slot<SettlementQuoteEntity>()
        every { quotes.save(capture(saved)) } answers { Uni.createFrom().item(saved.captured) }

        val quote = service.requestSettlementQuote(loan.id, "officer-1").await().indefinitely()

        assertThat(saved.captured.compensation).isEqualByComparingTo(quote.compensation.amount)
        assertThat(saved.captured.total).isEqualByComparingTo(quote.total.amount)
        return quote
    }

    @Test
    fun `compensation is charged only on principal that is still outstanding`() {
        val untouched = quoteAfterRepaying("0.00")
        val partlyRepaid = quoteAfterRepaying("800.00")

        assertThat(untouched.compensation).isEqualTo(eur("100.00"))
        assertThat(partlyRepaid.compensation).isEqualTo(eur("92.00"))
        assertThat(untouched.total - partlyRepaid.total).isEqualTo(eur("808.00"))
    }

    /** Quoted: principal 9,300.00, day interest [dayInterest]. Paid since: principal 100.00, interest 30.00. */
    private fun principalPostedAfterRepayment(dayInterest: String, creditInterest: String = "0.00"): Money =
        settledAfterRepayment(dayInterest, creditInterest).single { it.kind == PostingKind.SETTLEMENT }.amount

    private fun settledAfterRepayment(
        dayInterest: String = "0.00",
        creditInterest: String = "0.00",
        fee: String = "0.00",
        creditPrincipal: String = "0.00",
        repaidPrincipal: String = "100.00",
    ): List<LedgerPosting> {
        val loan = loan(LoanStatus.SETTLEMENT_QUOTED)
        val quoted = SettlementQuoteEntity().apply {
            id = UUID.randomUUID()
            loanId = loan.id.value
            validUntil = LocalDate.parse("2026-09-09")
            outstandingPrincipal = BigDecimal("9300.00")
            accruedInterest = BigDecimal(dayInterest)
            compensation = BigDecimal(fee)
            unappliedCredit = BigDecimal(creditInterest) + BigDecimal(creditPrincipal)
            unappliedCreditInterest = BigDecimal(creditInterest)
            total = outstandingPrincipal + accruedInterest + compensation - unappliedCredit
            currency = "EUR"
            createdAt = java.time.OffsetDateTime.parse("2026-08-01T00:00:00Z")
        }
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { quotes.findLatestUnsettled(loan.id.value) } returns Uni.createFrom().item(quoted)
        every { quotes.markSettled(any(), any()) } returns Uni.createFrom().item(1)
        val repayments = mockk<com.openbank.lending.application.port.out.LoanRepaymentRepository>(relaxed = true)
        every { repayments.voidsStarted(any()) } returns Uni.createFrom().item(emptySet())
        every { repayments.isVoidStarted(any()) } returns Uni.createFrom().item(false)
        every { repayments.findPending(any()) } returns Uni.createFrom().nullItem()
        every { repayments.findOpenExit(any()) } returns Uni.createFrom().nullItem()
        every { repayments.startExit(any()) } answers { Uni.createFrom().item(firstArg<LoanExit>()) }
        every { repayments.completeExit(any(), any()) } returns Uni.createFrom().item(1)
        every { repayments.settledAfter(loan.id, quoted.createdAt) } returns Uni.createFrom().item(
            mapOf(
                RepaymentComponent.PRINCIPAL to BigDecimal(repaidPrincipal),
                RepaymentComponent.INTEREST to BigDecimal("30.00"),
            ),
        )
        service.repayments = repayments
        val postings = mutableListOf<LedgerPosting>()
        every { ledger.postForReceipt(capture(postings)) } returns booked()
        stubPack()

        service.settle(loan.id, "officer-2").await().indefinitely()

        return postings
    }

    private fun feeAndPrincipal(postings: List<LedgerPosting>) =
        listOf(PostingKind.EARLY_REPAYMENT_COMPENSATION, PostingKind.SETTLEMENT)
            .map { kind -> postings.singleOrNull { it.kind == kind }?.amount }

    @Test
    fun `principal repaid after the quote lowers the compensation in proportion`() {
        assertThat(feeAndPrincipal(settledAfterRepayment(fee = "93.00"))).containsExactly(eur("92.00"), eur("9200.00"))
        // 100.00 was already credited in the quote, so the fee was charged on 9,200.00.
        assertThat(feeAndPrincipal(settledAfterRepayment(fee = "92.00", creditPrincipal = "100.00")))
            .containsExactly(eur("91.00"), eur("9100.00"))
        // 93.00 * 9,299.99 / 9,300.00 is 92.9999: rounded down.
        assertThat(feeAndPrincipal(settledAfterRepayment(fee = "93.0000", repaidPrincipal = "0.01")).first())
            .isEqualTo(eur("92.99"))
        assertThat(feeAndPrincipal(settledAfterRepayment(fee = "93.00", repaidPrincipal = "0.00")).first())
            .isEqualTo(eur("93.00"))
        assertThat(feeAndPrincipal(settledAfterRepayment(fee = "93.00", repaidPrincipal = "9300.00")))
            .containsExactly(null, null)
    }

    @Test
    fun `interest repaid after the quote never reduces the principal the settlement posts`() {
        assertThat(principalPostedAfterRepayment(dayInterest = "0.00")).isEqualTo(eur("9200.00"))
        assertThat(principalPostedAfterRepayment(dayInterest = "20.00")).isEqualTo(eur("9200.00"))
        assertThat(principalPostedAfterRepayment(dayInterest = "40.00")).isEqualTo(eur("9210.00"))
        assertThat(principalPostedAfterRepayment(dayInterest = "40.00", creditInterest = "25.00"))
            .isEqualTo(eur("9200.00"))
    }

    @Test
    fun `settle against an expired quote is refused fail-closed`() {
        val loan = loan(LoanStatus.SETTLEMENT_QUOTED)
        val expired = SettlementQuoteEntity().apply {
            id = UUID.randomUUID()
            loanId = loan.id.value
            validUntil = LocalDate.parse("2026-08-01")
            currency = "EUR"
        }
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { quotes.findLatestUnsettled(loan.id.value) } returns Uni.createFrom().item(expired)

        assertThatThrownBy { service.settle(loan.id, "officer-2").await().indefinitely() }
            .hasMessageContaining("expired")
    }

    @Test
    fun `withdrawal inside cooling-off unwinds with the day interest`() {
        val loan = loan(LoanStatus.ACTIVE)
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(emptyList())
        val postingSlot = mutableListOf<LedgerPosting>()
        every { ledger.postForReceipt(capture(postingSlot)) } returns booked()

        val unwound = service.withdraw(loan.id, "customer-1").await().indefinitely()

        assertThat(unwound.status).isEqualTo(LoanStatus.UNWOUND)
        assertThat(postingSlot.map { it.kind }).contains(PostingKind.WITHDRAWAL_UNWIND)
        assertThat(postingSlot.first().amount).isEqualTo(eur("12000.00"))
    }

    @Test
    fun `withdrawal after the cooling-off window is refused`() {
        val loan = loan(LoanStatus.ACTIVE, disbursedAt = OffsetDateTime.parse("2026-07-01T00:00:00Z"))
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)

        assertThatThrownBy { service.withdraw(loan.id, "customer-1").await().indefinitely() }
            .hasMessageContaining("cooling-off")
    }

    @Test
    fun `default below the DPD threshold is refused`() {
        val loan = loan(LoanStatus.DELINQUENT)
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(emptyList())

        assertThatThrownBy { service.markDefaulted(loan.id, "risk-1").await().indefinitely() }
            .hasMessageContaining("CRR")
    }

    @Test
    fun `termination checker must differ from the maker`() {
        val loan = loan(LoanStatus.FORBEARANCE_ASSESSED).copy(terminatedBy = "risk-maker")
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)

        assertThatThrownBy { service.decideTermination(loan.id, true, "risk-maker").await().indefinitely() }
            .hasMessageContaining("four-eyes")
    }

    @Test
    fun `decided termination carries the pack notice period`() {
        val loan = loan(LoanStatus.FORBEARANCE_ASSESSED).copy(terminatedBy = "risk-maker")
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        val slot = slot<Loan>()
        every { loans.update(capture(slot)) } answers { Uni.createFrom().item(slot.captured) }

        val noticed = service.decideTermination(loan.id, true, "compliance-1").await().indefinitely()

        assertThat(noticed.status).isEqualTo(LoanStatus.TERMINATION_NOTICED)
        assertThat(noticed.noticeEndsOn).isEqualTo(LocalDate.parse("2026-09-09"))
    }

    @Test
    fun `acceleration before the notice elapses is refused`() {
        val loan = loan(LoanStatus.TERMINATION_NOTICED).copy(noticeEndsOn = LocalDate.parse("2026-09-09"))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)

        assertThatThrownBy { service.accelerate(loan.id, "risk-1").await().indefinitely() }
            .hasMessageContaining("notice period")
    }

    // --- #3994/#5256: audit attribution on the two shared-helper event types -------------------
    //
    // `loan.withdrawn` and `loan.accelerated` are the only event types in this module built by a
    // shared, parameterised helper (TerminationService.emitDomainEvent) rather than by a per-event
    // payload builder, which is why the #5399 sweep patched their nine siblings and missed them.
    // Both reach `openbank.lending.events`, which audit-service consumes: without `sourceService`
    // AuditConsumer falls through to its topic table and records the row as TOPIC-attributed rather
    // than as the producer's own claim — a silent, successful default.
    //
    // The assertion reads the emitted payload the PRODUCTION code builds, parsed as JSON, so it
    // cannot pass on a key that is merely present as a substring somewhere else in the string.

    @Test
    fun `loan-withdrawn self-reports lending as its source service`() {
        val loan = loan(LoanStatus.ACTIVE)
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(emptyList())
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.withdraw(loan.id, "customer-1").await().indefinitely()

        val withdrawn = emitted.single { it.eventType == "loan.withdrawn" }
        val payload = ObjectMapper().readTree(withdrawn.payload)
        assertThat(payload.get("sourceService")?.asText()).isEqualTo("lending")
        assertThat(payload.get("eventType")?.asText()).isEqualTo("loan.withdrawn")
        assertExposureEnd(emitted, LoanStatus.UNWOUND)
    }

    @Test
    fun `loan-accelerated self-reports lending as its source service`() {
        val loan = loan(LoanStatus.TERMINATION_NOTICED).copy(noticeEndsOn = LocalDate.parse("2026-01-01"))
        stubPack()
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(emptyList())
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.accelerate(loan.id, "risk-1").await().indefinitely()

        val accelerated = emitted.single { it.eventType == "loan.accelerated" }
        val payload = ObjectMapper().readTree(accelerated.payload)
        assertThat(payload.get("sourceService")?.asText()).isEqualTo("lending")
        assertThat(payload.get("eventType")?.asText()).isEqualTo("loan.accelerated")
        assertThat(emitted.map { it.eventType }).doesNotContain(LOAN_EXPOSURE_FACT_EVENT)
    }

    private fun assertExposureEnd(emitted: List<LendingOutboxMessage>, status: LoanStatus) {
        val fact = ObjectMapper().readTree(emitted.single { it.eventType == LOAN_EXPOSURE_FACT_EVENT }.payload)
        assertThat(fact.path("kind").asText()).isEqualTo("ENDED")
        assertThat(fact.path("loanStatus").asText()).isEqualTo(status.name)
        assertThat(fact.path("effectiveAt").asText()).isEqualTo(clock.instant().toString())
    }

    @Test
    fun `transition policy refuses exits from terminal states`() {
        assertThatThrownBy {
            LoanTerminationPolicy.requireAllowed(LoanStatus.UNWOUND, LoanStatus.ACTIVE)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(LoanTerminationPolicy.isAllowed(LoanStatus.ACTIVE, LoanStatus.WITHDRAWN)).isTrue()
        assertThat(LoanTerminationPolicy.isAllowed(LoanStatus.SETTLEMENT_QUOTED, LoanStatus.CLOSED)).isFalse()
    }

    @Test
    fun `no termination step changes a loan that is being voided`() {
        val steps = mapOf<LoanStatus, List<(LoanId) -> Uni<*>>>(
            LoanStatus.ACTIVE to listOf(
                { id -> service.requestSettlementQuote(id, "risk") },
                { id -> service.markDelinquent(id, "risk") },
                { id -> service.withdraw(id, "risk") },
            ),
            LoanStatus.DELINQUENT to listOf({ id -> service.markDefaulted(id, "risk") }),
            LoanStatus.SETTLEMENT_QUOTED to listOf({ id -> service.settle(id, "risk") }),
            LoanStatus.FORBEARANCE_ASSESSED to listOf({ id -> service.proposeTermination(id, "DEFAULT_DPD", "risk") }),
            LoanStatus.TERMINATION_NOTICED to listOf({ id -> service.accelerate(id, "risk") }),
        )
        steps.forEach { (status, calls) ->
            val loan = loan(status)
            every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
            receipts.startVoid(loan.id, UUID.randomUUID(), OffsetDateTime.now(clock)).await().indefinitely()
            calls.forEach { call ->
                org.assertj.core.api.Assertions.assertThatThrownBy { call(loan.id).await().indefinitely() }
                    .hasMessageContaining("is being voided")
            }
        }
        io.mockk.verify(exactly = 0) { loans.update(any()) }
        io.mockk.verify(exactly = 0) { ledger.postForReceipt(any()) }
    }
}
