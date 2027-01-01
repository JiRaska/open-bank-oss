// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.admission.PaymentLimitAnswer
import com.openbank.libs.fincrime.admission.PaymentLimitSettlement
import com.openbank.libs.observability.DomainMetrics
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.AmlCasePort
import com.openbank.sepa.application.port.out.FraudScoringPort
import com.openbank.sepa.application.port.out.PaymentLimitPort
import com.openbank.sepa.application.port.out.SanctionsScreeningPort
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.SettlementPort
import com.openbank.sepa.domain.model.SchemeVerdict
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaSchemeDispatch
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** ADR-0374 D5: when the activities reserve against the account limits, and when they confirm or release. */
class SepaPaymentActivitiesLimitTest {

    private val paymentRepository = mockk<SepaPaymentRepository>()
    private val schemeGatewayPort = mockk<SchemeGatewayPort>()
    private val settlementPort = mockk<SettlementPort>()
    private val paymentLimits = mockk<PaymentLimitPort>()
    private val dispatch = InMemorySchemeDispatch(paymentRepository)

    private val paymentId = UUID.randomUUID()
    private val payment = SepaPayment(
        id = paymentId,
        idempotencyKey = "key-1",
        type = SepaPaymentType.SCT,
        status = SepaPaymentStatus.RECEIVED,
        debtorAccountId = UUID.randomUUID(),
        debtorIban = "DE89370400440532013000",
        debtorName = "Alice",
        creditorIban = "GB29NWBK60161331926819",
        creditorName = "Bob",
        creditorBic = null,
        amount = Money.of(BigDecimal("100.00"), "EUR"),
        remittanceInfo = null,
        endToEndId = "E2E001",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        completedAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private val activities = activities()

    private fun activities(debtorStanding: DebtorStandingCheck = fixedStanding(mayDebit = true)) = TestableActivities(
        paymentRepository,
        mockk<SanctionsScreeningPort>(),
        mockk<AmlCasePort>(),
        mockk<FraudScoringPort>(),
        schemeGatewayPort,
        settlementPort,
        clock = Clock.systemUTC(),
        metrics = mockk<DomainMetrics>(relaxed = true),
        schemeSubmissionEnabled = true,
        schemeDispatch = dispatch,
        debtorStanding = debtorStanding,
        paymentLimits = paymentLimits,
    )

    @BeforeEach
    fun setUp() {
        every { paymentLimits.enabled } returns true
        every { paymentLimits.reserve(any()) } returns Uni.createFrom().item(PaymentLimitAnswer.RESERVED)
        every { paymentLimits.settle(any(), any()) } returns Uni.createFrom().voidItem()
        coEvery { paymentRepository.update(any(), any()) } answers { firstArg() }
    }

    @Test
    fun `a re-drive after the status commit retries only the recorded limit decision`() {
        val rejected = payment.copy(status = SepaPaymentStatus.REJECTED)
        coEvery { paymentRepository.findById(paymentId) } returns rejected
        dispatch.current = SepaSchemeDispatch(tracked = true, claimedAt = DUE_AT, verdict = SchemeVerdict.REJECTED)

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)
        verify(exactly = 1) { paymentLimits.settle(rejected, PaymentLimitSettlement.RELEASE) }
        verify(exactly = 0) { paymentLimits.reserve(any()) }
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { settlementPort.settle(any(), any()) }
        coVerify(exactly = 0) { paymentRepository.update(any(), any()) }
    }

    @Test
    fun `a booking rejection cannot reverse the stored scheme acceptance on re-drive`() {
        val rejected = payment.copy(status = SepaPaymentStatus.REJECTED)
        coEvery { paymentRepository.findById(paymentId) } returns rejected
        dispatch.current = SepaSchemeDispatch(tracked = true, claimedAt = DUE_AT, verdict = SchemeVerdict.ACCEPTED)

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)
        verify(exactly = 1) { paymentLimits.settle(rejected, PaymentLimitSettlement.CONFIRM) }
        verify(exactly = 0) { paymentLimits.settle(any(), PaymentLimitSettlement.RELEASE) }
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
    }

    @Test
    fun `status without a recorded scheme verdict cannot settle a reservation`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.REJECTED)
        listOf(
            SepaSchemeDispatch(tracked = false),
            SepaSchemeDispatch(tracked = true, claimedAt = DUE_AT),
        ).forEach { record ->
            dispatch.current = record
            assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)
        }
        verify(exactly = 0) { paymentLimits.settle(any(), any()) }
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
    }

    @Test
    fun `a re-drive releases the reservation of a payment that ended unsent`() {
        val rejected = payment.copy(status = SepaPaymentStatus.REJECTED)
        coEvery { paymentRepository.findById(paymentId) } returns rejected
        dispatch.current = SepaSchemeDispatch(tracked = true)

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)

        verify(exactly = 1) { paymentLimits.settle(rejected, PaymentLimitSettlement.RELEASE) }
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
    }

    @Test
    fun `a limit refusal rejects before the gateway`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        every { paymentLimits.reserve(any()) } returns Uni.createFrom().item(PaymentLimitAnswer.REFUSED)

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)

        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        verify(exactly = 0) { paymentLimits.settle(any(), any()) }
    }

    @Test
    fun `a limit refusal releases the claim so that the rejection can be stored`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        every { paymentLimits.reserve(any()) } returns Uni.createFrom().item(PaymentLimitAnswer.REFUSED)
        judgeWritesLikeTheRepository()

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)

        assertThat(dispatch.current.claimedAt).isNull()
    }

    @Test
    fun `a local gateway refusal of a reserved payment stores the rejection and releases the reservation`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = false, reasonCode = "RC01", transmitted = false)
        judgeWritesLikeTheRepository()

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.REJECTED)

        assertThat(dispatch.current.claimedAt).isNull()
        verify(exactly = 1) { paymentLimits.settle(validated, PaymentLimitSettlement.RELEASE) }
    }

    @Test
    fun `a missing limit answer leaves an unsent payment eligible for retry`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        every { paymentLimits.reserve(any()) } returns Uni.createFrom().item(PaymentLimitAnswer.UNAVAILABLE)

        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.VALIDATED)
        assertThat(dispatch.current.claimedAt).isNull()

        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        verify(exactly = 0) { paymentLimits.settle(any(), any()) }
    }

    @Test
    fun `a debtor standing refusal releases the reservation an earlier attempt may have kept`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        val standing = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }

        activities(debtorStanding = standing.check()).submitToScheme(paymentId)

        verify(exactly = 1) { paymentLimits.settle(any(), PaymentLimitSettlement.RELEASE) }
        verify(exactly = 0) { paymentLimits.reserve(any()) }
    }

    /** The repository judges every lifecycle write against the dispatch record under the row lock. */
    private fun judgeWritesLikeTheRepository() {
        coEvery { paymentRepository.update(any(), any()) } answers {
            val next = firstArg<SepaPayment>()
            dispatch.current.validateTransition(SepaPaymentStatus.VALIDATED, next.status, answer = null)
            next
        }
    }
}
