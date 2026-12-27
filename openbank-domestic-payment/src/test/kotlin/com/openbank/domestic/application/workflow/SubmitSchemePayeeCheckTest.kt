// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountIdLookup
import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.CustomerNotificationPort
import com.openbank.domestic.application.port.out.DomesticBookingWrites
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.application.port.out.customerSafeReason
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.libs.domain.money.Money
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * What `submitScheme` does about an in-house payee before it claims the dispatch (#19345), and what it answers
 * when another attempt got there first. The rest of the activity is in [DomesticPaymentActivitiesImplTest].
 */
class SubmitSchemePayeeCheckTest {
    // Field initialisers run per test: JUnit 5 creates a fresh instance for every test method.
    private val paymentRepository: DomesticPaymentRepository = mockk()
    private val bookingWrites: DomesticBookingWrites = mockk()
    private val eventPublisher: DomesticPaymentEventPublisher = mockk()
    private val schemeGatewayPort: SchemeGatewayPort = mockk()
    private val accountLookupPort: AccountLookupPort = mockk()
    private val customerNotificationPort: CustomerNotificationPort = mockk()
    private val ownerPartyId: UUID = UUID.randomUUID()

    private val activities = object : DomesticPaymentActivitiesImpl(
        paymentRepository,
        bookingWrites,
        eventPublisher,
        screeningPort = mockk(),
        amlCasePort = mockk(),
        fraudScoringPort = mockk(),
        schemeGatewayPort = schemeGatewayPort,
        settlementPort = mockk(),
        accountLookupPort = accountLookupPort,
        customerNotificationPort = customerNotificationPort,
        clock = Clock.systemUTC(),
        metrics = mockk(relaxed = true),
        schemeSubmissionEnabled = true,
        fraudEnforcementMetrics = mockk(relaxed = true),
        fraudEnforcementEnabled = false,
        debtorStanding = debtorStandingCheck(),
        noticeRetry = mockk(relaxed = true),
        paymentLimits = noPaymentLimits(),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    @BeforeEach
    fun setUp() {
        coEvery { bookingWrites.acceptForBooking(any(), any()) } answers { firstArg() }
        every { eventPublisher.statusChangedPayload(any(), any()) } returns "{\"event\":\"status-changed\"}"
        coEvery { paymentRepository.claimSchemeDispatch(any(), any()) } returns true
        coEvery { accountLookupPort.findPartyByAccountId(any()) } returns ownerPartyId
        coJustRun { customerNotificationPort.notifyPaymentFailed(any(), any(), any(), any(), any()) }
    }

    private fun inHouse(scope: DomesticTransferScope = DomesticTransferScope.INTERNAL_CLIENT) =
        payment().copy(transferScope = scope)

    private fun assertRejectedUnsent(payment: DomesticPayment) {
        val updated = slot<DomesticPayment>()
        coEvery { paymentRepository.findById(payment.id) } returns payment
        coEvery { paymentRepository.rejectUndispatched(capture(updated), any()) } answers { firstArg() }

        assertThat(activities.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertThat(updated.captured.rejectReason).isEqualTo(DomesticRejectReason.INVALID_ACCOUNT_NUMBER)
        assertThat(updated.captured.rejectDetail).isEqualTo("rejected before transmission: AC01")
        coVerify(exactly = 0) {
            paymentRepository.claimSchemeDispatch(any(), any())
            schemeGatewayPort.submit(any())
            bookingWrites.acceptForBooking(any(), any())
        }
        coVerify(exactly = 1) {
            customerNotificationPort.notifyPaymentFailed(
                payment.id,
                ownerPartyId,
                any(),
                any(),
                customerSafeReason(DomesticRejectReason.INVALID_ACCOUNT_NUMBER),
            )
        }
    }

    private fun assertSubmitted(payment: DomesticPayment) {
        coEvery { paymentRepository.findById(payment.id) } returns payment
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(accepted = true, reasonCode = null)

        assertThat(activities.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.SENT_TO_CLEARING)
        coVerify(exactly = 1) { schemeGatewayPort.submit(payment) }
    }

    @Test
    fun `submitScheme rejects an in-house payment whose payee does not exist, unclaimed and unsent`() {
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns AccountIdLookup.NotFound

        assertRejectedUnsent(inHouse())

        coVerify(exactly = 1) { accountLookupPort.findAccountIdByIban("CZ2501000000009876543211") }
    }

    @Test
    fun `submitScheme applies the same rejection to a transfer between own accounts`() {
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns AccountIdLookup.NotFound

        assertRejectedUnsent(inHouse(DomesticTransferScope.OWN_ACCOUNTS))
    }

    @Test
    fun `submitScheme rejects in-house coordinates that denote no issuable account without asking about them`() {
        assertRejectedUnsent(inHouse().copy(creditorAccountNumber = "1234567890"))

        coVerify(exactly = 0) { accountLookupPort.findAccountIdByIban(any()) }
    }

    @Test
    fun `submitScheme never rejects an in-house payment because account-service cannot answer`() {
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns AccountIdLookup.Unavailable

        assertSubmitted(inHouse())
    }

    /** Waits out the real eight-second limit. */
    @Test
    fun `submitScheme goes on when the payee lookup hangs`() {
        coEvery { accountLookupPort.findAccountIdByIban(any()) } coAnswers { awaitCancellation() }

        assertSubmitted(inHouse())
    }

    @Test
    fun `submitScheme rejects an in-house payee that may not be credited, unclaimed and unsent`() {
        val payment = inHouse()
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns
            AccountIdLookup.Found(UUID.randomUUID(), mayCredit = false)
        val updated = slot<DomesticPayment>()
        coEvery { paymentRepository.findById(payment.id) } returns payment
        coEvery { paymentRepository.rejectUndispatched(capture(updated), any()) } answers { firstArg() }

        assertThat(activities.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertThat(updated.captured.rejectReason).isEqualTo(DomesticRejectReason.BENEFICIARY_ACCOUNT_CLOSED)
        assertThat(updated.captured.rejectDetail).isEqualTo("rejected before transmission: AC04")
        coVerify(exactly = 0) {
            paymentRepository.claimSchemeDispatch(any(), any())
            schemeGatewayPort.submit(any())
        }
    }

    @Test
    fun `submitScheme does not reject an in-house payee whose standing does not say mayCredit`() {
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns
            AccountIdLookup.Found(UUID.randomUUID(), mayCredit = null)

        assertSubmitted(inHouse())
    }

    @Test
    fun `submitScheme looks up an existing in-house payee once, and an external payee never`() {
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns
            AccountIdLookup.Found(UUID.randomUUID(), mayCredit = true)

        assertSubmitted(payment())
        coVerify(exactly = 0) { accountLookupPort.findAccountIdByIban(any()) }

        assertSubmitted(inHouse())
        coVerify(exactly = 1) { accountLookupPort.findAccountIdByIban(any()) }
    }

    @Test
    fun `submitScheme does not reject a payment that may already have been sent, even if its payee is gone`() {
        val dispatched = inHouse().copy(schemeDispatchedAt = Instant.parse("2026-08-09T10:15:30Z"))
        coEvery { paymentRepository.findById(dispatched.id) } returns dispatched
        coEvery { paymentRepository.claimSchemeDispatch(dispatched.id, any()) } returns false
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns AccountIdLookup.NotFound

        assertThat(activities.submitScheme(dispatched.id)).isEqualTo(DomesticPaymentStatus.VALIDATED)

        coVerify(exactly = 0) { paymentRepository.rejectUndispatched(any(), any()) }
    }

    @Test
    fun `submitScheme tells nobody about a rejection that another attempt's dispatch claim prevented`() {
        val payment = inHouse()
        coEvery { paymentRepository.findById(payment.id) } returns payment
        coEvery { accountLookupPort.findAccountIdByIban(any()) } returns AccountIdLookup.NotFound
        coEvery { paymentRepository.rejectUndispatched(any(), any()) } throws IllegalStateException("claimed")

        assertThatThrownBy { activities.submitScheme(payment.id) }.hasMessage("claimed")

        coVerify(exactly = 0) {
            paymentRepository.update(any(), any())
            schemeGatewayPort.submit(any())
            customerNotificationPort.notifyPaymentFailed(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `submitScheme answers the status another attempt wrote when its own dispatch claim is refused`() {
        val payment = payment()
        coEvery { paymentRepository.findById(payment.id) } returnsMany
            listOf(payment, payment.copy(status = DomesticPaymentStatus.REJECTED))
        coEvery { paymentRepository.claimSchemeDispatch(payment.id, any()) } returns false

        assertThat(activities.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
    }

    private fun payment() = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "dom-idem-activity",
        status = DomesticPaymentStatus.VALIDATED,
        debtorAccountId = UUID.randomUUID(),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Alice Example",
        creditorAccountNumber = "9876543211",
        creditorBankCode = "0100",
        creditorName = "Brno Utility",
        amount = Money.of(BigDecimal("1500.00"), "CZK"),
        variableSymbol = "2026001",
        specificSymbol = null,
        constantSymbol = "0308",
        messageForPayee = "Utility bill",
        priority = DomesticPaymentPriority.URGENT,
        transferScope = DomesticTransferScope.EXTERNAL,
        technicalAccountCode = null,
        statementLabel = "Monthly settlement",
        endToEndId = "DOMU123",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )
}
