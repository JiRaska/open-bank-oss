// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountIdLookup
import com.openbank.domestic.application.port.out.DomesticBookingWrites
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitPort
import com.openbank.domestic.application.port.out.PaymentLimitSettlement
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeGatewayUnavailableException
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.application.usecase.PaymentLimitGuard
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.observability.PaymentLimitMetrics
import com.openbank.libs.domain.money.Money
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * ADR-0374 D5: what `submitScheme` does with the debtor account's payment limit. [calls] records the limit
 * calls, the stored statuses and the submission in the order they happen.
 */
class PaymentLimitBeforeSubmissionTest {
    private val calls = mutableListOf<String>()
    private var answer = PaymentLimitAnswer.RESERVED
    private var settlement = PaymentLimitSettlement.DONE
    private var payment = payment()
    private var attempt = ActivityAttempt(1, null)
    private var submit: () -> SchemeSubmissionOutcome = { SchemeSubmissionOutcome(accepted = true, reasonCode = null) }
    private val registry = SimpleMeterRegistry()

    private var beforeReserveReturns: suspend () -> Unit = {}
    private val limits = object : PaymentLimitPort {
        override suspend fun reserve(payment: DomesticPayment): PaymentLimitAnswer {
            calls += "reserve"
            beforeReserveReturns()
            return answer
        }

        override suspend fun confirm(payment: DomesticPayment) = settlement.also { calls += "confirm" }
        override suspend fun release(payment: DomesticPayment) = settlement.also { calls += "release" }
    }

    private fun store(updated: DomesticPayment) = updated.also {
        payment = it
        calls += it.status.name
    }

    private val repository: DomesticPaymentRepository = mockk {
        coEvery { findById(any()) } answers { payment }
        coEvery { update(any(), any()) } answers { store(firstArg()) }
        coEvery { rejectUndispatched(any(), any()) } answers { store(firstArg()) }
        coEvery { clearSchemeDispatch(any()) } answers { payment = payment.copy(schemeDispatchedAt = null) }
        coEvery { claimSchemeDispatch(any(), any()) } answers {
            (payment.status == DomesticPaymentStatus.VALIDATED && payment.schemeDispatchedAt == null).also {
                if (it) payment = payment.copy(schemeDispatchedAt = secondArg())
            }
        }
    }
    private val bookingWrites: DomesticBookingWrites = mockk {
        coEvery { acceptForBooking(any(), any()) } answers { store(firstArg()) }
    }
    private val events: DomesticPaymentEventPublisher = mockk {
        every { statusChangedPayload(any(), any()) } returns "{}"
    }
    private val scheme: SchemeGatewayPort = mockk {
        coEvery { submit(any()) } answers {
            calls += "submit"
            this@PaymentLimitBeforeSubmissionTest.submit()
        }
    }

    private fun rail(enabled: Boolean = true) = object : DomesticPaymentActivitiesImpl(
        repository,
        bookingWrites,
        events,
        screeningPort = mockk(),
        amlCasePort = mockk(),
        fraudScoringPort = mockk(),
        schemeGatewayPort = scheme,
        settlementPort = mockk(),
        accountLookupPort = mockk(relaxed = true) {
            coEvery { findAccountIdByIban(any()) } returns AccountIdLookup.Found(UUID.randomUUID(), mayCredit = true)
        },
        customerNotificationPort = mockk(relaxed = true),
        clock = Clock.systemUTC(),
        metrics = mockk(relaxed = true),
        schemeSubmissionEnabled = true,
        fraudEnforcementMetrics = mockk(relaxed = true),
        fraudEnforcementEnabled = false,
        debtorStanding = debtorStandingCheck(),
        noticeRetry = mockk(relaxed = true),
        paymentLimits = PaymentLimitGuard(limits, PaymentLimitMetrics().also { it.bindTo(registry) }, enabled),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
        override fun currentAttempt(): ActivityAttempt = attempt
    }

    private fun count(answer: String) =
        registry.counter(PaymentLimitMetrics.ANSWERS_METRIC, "rail", "DOMESTIC", "outcome", answer).count()

    private fun settlementFailures() =
        registry.counter(PaymentLimitMetrics.SETTLEMENT_FAILURES_METRIC, "rail", "DOMESTIC").count()

    @Test
    fun `an accepted payment is reserved before it is sent and confirmed after it is stored`() {
        rail().submitScheme(payment.id)

        assertThat(calls).containsExactly("reserve", "submit", "SENT_TO_CLEARING", "confirm")
        assertThat(count("reserved")).isEqualTo(1.0)
    }

    @Test
    fun `a payment the scheme refuses gives its amount back once the refusal is stored`() {
        submit = { SchemeSubmissionOutcome(accepted = false, reasonCode = "AC04") }

        rail().submitScheme(payment.id)

        assertThat(calls).containsExactly("reserve", "submit", "REJECTED", "release")
    }

    @ParameterizedTest
    @EnumSource(PaymentLimitAnswer::class, names = ["OVER_LIMIT", "OTHER_CURRENCY"])
    fun `a refused reservation ends the payment unsent`(refusal: PaymentLimitAnswer) {
        answer = refusal

        assertThat(rail().submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertThat(calls).startsWith("reserve", "REJECTED").doesNotContain("submit", "confirm")
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.AMOUNT_LIMIT_EXCEEDED)
    }

    @Test
    fun `without an answer nothing is sent, the attempt is repeated and the last one rejects`() {
        answer = PaymentLimitAnswer.UNAVAILABLE

        assertThatThrownBy { rail().submitScheme(payment.id) }.isInstanceOf(ApplicationFailure::class.java)
        assertThat(calls).containsExactly("reserve")
        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.VALIDATED)

        attempt = ActivityAttempt(DebtorStandingRetry.MAX_ATTEMPTS, null)
        assertThat(rail().submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertThat(calls).doesNotContain("submit")
        assertThat(count("unavailable")).isEqualTo(2.0)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `while the outcome is unclear or the payment can be sent again, the amount stays reserved`(left: Boolean) {
        submit =
            { throw SchemeGatewayUnavailableException(IllegalStateException("down"), requestLeftThisProcess = left) }

        assertThat(rail().submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.VALIDATED)

        assertThat(calls).containsExactly("reserve", "submit")
    }

    @Test
    fun `a payment that was never sent gives its amount back when it is abandoned`() {
        val rejected = runBlocking { rail().rejectNeverSent(payment.id, FailedStep.NoObjection) }

        assertThat(rejected).isTrue()
        assertThat(calls).containsExactly("REJECTED", "release")
    }

    @Test
    fun `a failed confirmation does not change the payment and is counted`() {
        settlement = PaymentLimitSettlement.FAILED

        assertThat(rail().submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.SENT_TO_CLEARING)

        assertThat(settlementFailures()).isEqualTo(1.0)
    }

    @Test
    fun `a cancellation that releases before reserve completes is reconciled on the lost claim`() {
        beforeReserveReturns = {
            store(payment.transitionTo(DomesticPaymentStatus.CANCELLED, clock = Clock.systemUTC()))
            settlement = PaymentLimitSettlement.NONE
            limits.release(payment)
            settlement = PaymentLimitSettlement.DONE
        }

        assertThat(rail().submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.CANCELLED)
        assertThat(calls).containsExactly("reserve", "CANCELLED", "release", "release")
    }

    @Test
    fun `a retry after a failed confirmation only confirms the stored acceptance`() {
        settlement = PaymentLimitSettlement.FAILED
        val activities = rail()
        activities.submitScheme(payment.id)
        settlement = PaymentLimitSettlement.DONE

        assertThat(activities.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.SENT_TO_CLEARING)
        assertThat(calls).containsExactly("reserve", "submit", "SENT_TO_CLEARING", "confirm", "confirm")
        assertThat(settlementFailures()).isEqualTo(1.0)
    }

    @Test
    fun `a retry releases a failed cancellation without reserving or submitting again`() {
        payment = payment.transitionTo(DomesticPaymentStatus.CANCELLED, clock = Clock.systemUTC())
        settlement = PaymentLimitSettlement.FAILED
        val activities = rail()
        activities.submitScheme(payment.id)
        settlement = PaymentLimitSettlement.DONE

        assertThat(activities.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.CANCELLED)
        assertThat(calls).containsExactly("release", "release")
    }

    @ParameterizedTest
    @EnumSource(DomesticPaymentStatus::class, names = ["VALIDATED", "REJECTED"])
    fun `a dispatch marker never authorizes release even after a booking rejection`(status: DomesticPaymentStatus) {
        payment = payment.copy(schemeDispatchedAt = Instant.now())
        if (status == DomesticPaymentStatus.REJECTED) {
            payment = payment.transitionTo(DomesticPaymentStatus.SENT_TO_CLEARING, clock = Clock.systemUTC())
                .transitionTo(
                    DomesticPaymentStatus.REJECTED,
                    DomesticRejectReason.BENEFICIARY_ACCOUNT_CLOSED,
                    clock = Clock.systemUTC(),
                )
        }

        assertThat(rail().submitScheme(payment.id)).isEqualTo(status)
        assertThat(calls).isEmpty()
    }

    @Test
    fun `transfers between own accounts are not limited`() {
        payment = payment.copy(transferScope = DomesticTransferScope.OWN_ACCOUNTS)

        rail().submitScheme(payment.id)

        assertThat(calls).containsExactly("submit", "SENT_TO_CLEARING")
    }

    @Test
    fun `with the switch off no limit is asked for`() {
        rail(enabled = false).submitScheme(payment.id)

        assertThat(calls).containsExactly("submit", "SENT_TO_CLEARING")
    }

    private fun payment() = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "dom-idem-limit",
        status = DomesticPaymentStatus.VALIDATED,
        debtorAccountId = UUID.randomUUID(),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Alice Example",
        creditorAccountNumber = "9876543211",
        creditorBankCode = "0100",
        creditorName = "Brno Utility",
        amount = Money.of(BigDecimal("1500.00"), "CZK"),
        variableSymbol = null,
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = null,
        priority = DomesticPaymentPriority.STANDARD,
        transferScope = DomesticTransferScope.EXTERNAL,
        technicalAccountCode = null,
        statementLabel = null,
        endToEndId = "DOMLIMIT",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )
}
