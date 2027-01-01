// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.libs.observability.DomainMetrics
import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.AmlCasePort
import com.openbank.sepa.application.port.out.FraudScoreOutcome
import com.openbank.sepa.application.port.out.FraudScoringPort
import com.openbank.sepa.application.port.out.PaymentLimitAnswer
import com.openbank.sepa.application.port.out.PaymentLimitPort
import com.openbank.sepa.application.port.out.PaymentLimitSettlement
import com.openbank.sepa.application.port.out.PaymentRejectedNoticePort
import com.openbank.sepa.application.port.out.SanctionsScreeningPort
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepa.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepa.application.port.out.ScreeningUnavailableException
import com.openbank.sepa.application.port.out.SepaBookingAgeSnapshot
import com.openbank.sepa.application.port.out.SepaBookingQuery
import com.openbank.sepa.application.port.out.SepaPaymentOutboxMessage
import com.openbank.sepa.application.port.out.SepaPaymentRepository
import com.openbank.sepa.application.port.out.SettlementOutcome
import com.openbank.sepa.application.port.out.SettlementPort
import com.openbank.sepa.domain.model.SchemeVerdict
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaRejectReason
import com.openbank.sepa.domain.model.SepaSchemeDispatch
import io.mockk.CapturingSlot
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.smallrye.mutiny.Uni
import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class SepaPaymentActivitiesImplTest {

    private lateinit var paymentRepository: SepaPaymentRepository
    private lateinit var screeningPort: SanctionsScreeningPort
    private lateinit var amlCasePort: AmlCasePort
    private lateinit var fraudScoringPort: FraudScoringPort
    private lateinit var schemeGatewayPort: SchemeGatewayPort
    private lateinit var settlementPort: SettlementPort
    private lateinit var metrics: DomainMetrics
    private val paymentLimits = mockk<PaymentLimitPort>()
    private lateinit var dispatch: InMemorySchemeDispatch
    private lateinit var activities: SepaPaymentActivitiesImpl

    private val clock = Clock.systemUTC()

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

    @BeforeEach
    fun setUp() {
        paymentRepository = mockk()
        screeningPort = mockk()
        amlCasePort = mockk()
        fraudScoringPort = mockk()
        schemeGatewayPort = mockk()
        settlementPort = mockk()
        metrics = mockk(relaxed = true)
        dispatch = InMemorySchemeDispatch(paymentRepository)
        every { paymentLimits.enabled } returns true
        every { paymentLimits.reserve(any()) } returns Uni.createFrom().item(PaymentLimitAnswer.RESERVED)
        every { paymentLimits.settle(any(), any()) } returns Uni.createFrom().voidItem()
        activities = TestableActivities(
            paymentRepository,
            screeningPort,
            amlCasePort,
            fraudScoringPort,
            schemeGatewayPort,
            settlementPort,
            clock = clock,
            metrics = metrics,
            schemeSubmissionEnabled = true,
            schemeDispatch = dispatch,
            paymentLimits = paymentLimits,
        )
        coJustRun { amlCasePort.openCase(any()) }
        coEvery { settlementPort.settle(any(), any()) } returns
            SettlementOutcome(settled = true, transactionId = UUID.randomUUID())
        stubSettlementCompletion()
        coEvery { paymentRepository.update(any(), any()) } answers { firstArg() }
    }

    private fun stubSettlementCompletion(onMessage: (SepaPaymentOutboxMessage) -> Unit = {}) {
        coEvery { paymentRepository.completeSettlement(any(), any(), any(), any()) } answers {
            val completed = firstArg<SepaPayment>().transitionTo(
                SepaPaymentStatus.COMPLETED,
                clock = Clock.fixed(thirdArg(), ZoneOffset.UTC),
            ).copy(transactionId = secondArg())
            onMessage(arg<(SepaPayment) -> SepaPaymentOutboxMessage>(3)(completed))
            completed
        }
    }

    @Test
    fun `settlement response uses explicit completion after return intent commits during network`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        var current = validated
        val bookedId = UUID.randomUUID()
        val firstReceipt = Instant.parse("2026-01-02T00:00:00Z")
        coEvery { paymentRepository.findById(paymentId) } answers { current }
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(true, null)
        coEvery { paymentRepository.update(any(), any()) } answers {
            firstArg<SepaPayment>().also { current = it }
        }
        coEvery { settlementPort.settle(any(), any()) } answers {
            // The return intent commits while the validated request is outstanding. Its revision
            // is newer than the snapshot the strict settlement adapter is about to confirm.
            current = current.copy(
                revision = current.revision + 1,
                returnIntent = com.openbank.sepa.domain.model.SepaReturnIntent(
                    null,
                    firstReceipt,
                    "AM09",
                    "actor",
                    "ROLE_API",
                    "original-correlation",
                ),
            )
            SettlementOutcome(true, bookedId)
        }
        coEvery { paymentRepository.completeSettlement(any(), bookedId, any(), any()) } answers {
            assertThat(firstArg<SepaPayment>().revision).isLessThan(current.revision)
            assertThat(current.returnIntent?.firstReceivedAt).isEqualTo(firstReceipt)
            assertThat(current.returnIntent?.idempotencyKey(paymentId)).isEqualTo("sepa-reversal-$paymentId")
            current.copy(status = SepaPaymentStatus.COMPLETED, transactionId = bookedId)
        }
        assertThat(activities.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.COMPLETED)
        coVerify(exactly = 1) { paymentRepository.completeSettlement(any(), bookedId, any(), any()) }
        coVerify(exactly = 0) { paymentRepository.update(match { it.status == SepaPaymentStatus.COMPLETED }, any()) }
    }

    @Test
    fun `screenPayment returns CLEAR when both names are clear`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } returns
            ScreeningResult("Alice", ScreeningRole.DEBTOR, ScreeningMatchStatus.CLEAR, 0.0, null)
        coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } returns
            ScreeningResult("Bob", ScreeningRole.CREDITOR, ScreeningMatchStatus.CLEAR, 0.0, null)

        val result = activities.screenPayment(paymentId)

        assertThat(result).isEqualTo(ScreeningDecision.CLEAR)
    }

    @Test
    fun `screenPayment returns BLOCK when a HIT is detected`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } returns
            ScreeningResult("Alice", ScreeningRole.DEBTOR, ScreeningMatchStatus.HIT, 0.99, "SanctionedEntity")
        coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } returns
            ScreeningResult("Bob", ScreeningRole.CREDITOR, ScreeningMatchStatus.CLEAR, 0.0, null)

        val result = activities.screenPayment(paymentId)

        assertThat(result).isEqualTo(ScreeningDecision.BLOCK)
        coVerify { amlCasePort.openCase(any()) }
    }

    // Issue #5049: openbank_sanctions_screenings_total / openbank_sanctions_hits_total had NO
    // call site anywhere in this class -- sanctions-service itself has no "role" concept of its
    // own, so these can only be recorded here, by the caller that knows which side of the
    // payment each screened name is.
    @Test
    fun `screenPayment records sanctionsScreening for both roles and no hit when both are clear`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } returns
            ScreeningResult("Alice", ScreeningRole.DEBTOR, ScreeningMatchStatus.CLEAR, 0.0, null)
        coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } returns
            ScreeningResult("Bob", ScreeningRole.CREDITOR, ScreeningMatchStatus.CLEAR, 0.0, null)

        activities.screenPayment(paymentId)

        verify(exactly = 1) { metrics.sanctionsScreening("debtor") }
        verify(exactly = 1) { metrics.sanctionsScreening("creditor") }
        verify(exactly = 0) { metrics.sanctionsHit(any(), any()) }
    }

    @Test
    fun `screenPayment records a block-severity hit only for the debtor that HIT`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } returns
            ScreeningResult("Alice", ScreeningRole.DEBTOR, ScreeningMatchStatus.HIT, 0.99, "SanctionedEntity")
        coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } returns
            ScreeningResult("Bob", ScreeningRole.CREDITOR, ScreeningMatchStatus.CLEAR, 0.0, null)

        activities.screenPayment(paymentId)

        verify(exactly = 1) { metrics.sanctionsHit("debtor", "block") }
        verify(exactly = 0) { metrics.sanctionsHit("creditor", any()) }
    }

    @Test
    fun `screenPayment records review-severity for a POTENTIAL_HIT, not block`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } returns
            ScreeningResult("Alice", ScreeningRole.DEBTOR, ScreeningMatchStatus.POTENTIAL_HIT, 0.7, "MaybeMatch")
        coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } returns
            ScreeningResult("Bob", ScreeningRole.CREDITOR, ScreeningMatchStatus.CLEAR, 0.0, null)

        activities.screenPayment(paymentId)

        verify(exactly = 1) { metrics.sanctionsHit("debtor", "review") }
        verify(exactly = 0) { metrics.sanctionsHit("debtor", "block") }
    }

    @Test
    fun `screenPayment returns REVIEW on ScreeningUnavailableException`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), ScreeningRole.DEBTOR, any()) } throws
            ScreeningUnavailableException(RuntimeException("timeout"))
        coEvery { screeningPort.screen(any(), ScreeningRole.CREDITOR, any()) } throws
            ScreeningUnavailableException(RuntimeException("timeout"))

        val result = activities.screenPayment(paymentId)

        assertThat(result).isEqualTo(ScreeningDecision.REVIEW)
        coVerify { amlCasePort.openCase(any()) }
    }

    @Test
    fun `a cancelled AML case fails the screening attempt so that Temporal repeats it`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { screeningPort.screen(any(), any(), any()) } throws
            ScreeningUnavailableException(RuntimeException("timeout"))
        coEvery { amlCasePort.openCase(any()) } throws CancellationException("stopping")

        assertThatThrownBy { activities.screenPayment(paymentId) }.isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `validatePayment transitions payment to VALIDATED`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment

        activities.validatePayment(paymentId)

        coVerify {
            paymentRepository.update(
                match { it.status == SepaPaymentStatus.VALIDATED },
                any(),
            )
        }
    }

    @Test
    fun `rejectPayment transitions payment to REJECTED`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment

        activities.rejectPayment(paymentId)

        coVerify {
            paymentRepository.update(
                match { it.status == SepaPaymentStatus.REJECTED },
                any(),
            )
        }
    }

    @Test
    fun `shadowFraudScore logs non-ALLOW verdict and does not throw`(): Unit = runBlocking {
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { fraudScoringPort.score(any()) } returns
            FraudScoreOutcome(FraudVerdict.REVIEW, 75, "v1", listOf("velocity"))

        activities.shadowFraudScore(paymentId)
        // no assertion needed — test verifies no exception is thrown for non-ALLOW verdict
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

    /** The repository judges every lifecycle write against the dispatch record under the row lock. */
    private fun judgeWritesLikeTheRepository() {
        coEvery { paymentRepository.update(any(), any()) } answers {
            val next = firstArg<SepaPayment>()
            dispatch.current.validateTransition(SepaPaymentStatus.VALIDATED, next.status, answer = null)
            next
        }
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
    fun `submitToScheme advances a VALIDATED payment through PROCESSING to COMPLETED on scheme accept (ACSC)`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = true, reasonCode = null)

        val bookedTransactionId = UUID.randomUUID()
        coEvery { settlementPort.settle(any(), any()) } returns SettlementOutcome(true, bookedTransactionId)
        val result = activities.submitToScheme(paymentId)

        coVerify { paymentRepository.completeSettlement(any(), bookedTransactionId, any(), any()) }
        assertThat(result).isEqualTo(SepaPaymentStatus.COMPLETED)
        coVerify { paymentRepository.update(match { it.status == SepaPaymentStatus.PROCESSING }, any()) }
        coVerify { settlementPort.settle(match { it.status == SepaPaymentStatus.PROCESSING }, any()) }
        coVerify {
            paymentRepository.completeSettlement(
                match {
                    it.status == SepaPaymentStatus.PROCESSING
                },
                any(),
                any(),
                any(),
            )
        }
        verify(exactly = 1) { paymentLimits.settle(any(), PaymentLimitSettlement.CONFIRM) }
    }

    @Test
    fun `submitToScheme stays at PROCESSING when settlement is unavailable (fail open)`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = true, reasonCode = null)
        coEvery { settlementPort.settle(any(), any()) } throws
            com.openbank.sepa.application.port.out.SettlementUnavailableException("down")

        val result = activities.submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.PROCESSING)
        coVerify { paymentRepository.update(match { it.status == SepaPaymentStatus.PROCESSING }, any()) }
        coVerify(exactly = 0) { paymentRepository.completeSettlement(any(), any(), any(), any()) }
    }

    @Test
    fun `re-drive settles an accepted PROCESSING payment with an open booking clock under the same key`() {
        val held = payment.copy(status = SepaPaymentStatus.PROCESSING)
        coEvery { paymentRepository.findById(paymentId) } returns held
        val booked = UUID.randomUUID()
        coEvery { settlementPort.settle(any(), any()) } returns SettlementOutcome(true, booked)
        val redrive = redriveActivities(pending = true, schemeSubmissionEnabled = false)

        val result = redrive.submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.COMPLETED)
        // Settled against the durable due instant, not the re-drive's clock: same request as the first attempt.
        coVerify(exactly = 1) { settlementPort.settle(held, DUE_AT) }
        coVerify { paymentRepository.completeSettlement(held, booked, any(), any()) }
        // Never re-submitted to the scheme and never re-written to PROCESSING: only the booking is retried.
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { paymentRepository.update(any(), any()) }
    }

    @Test
    fun `re-drive of a still-unproven booking keeps the payment PROCESSING`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.PROCESSING)
        coEvery { settlementPort.settle(any(), any()) } throws
            com.openbank.sepa.application.port.out.SettlementUnavailableException("mismatch")

        val result = redriveActivities(pending = true).submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.PROCESSING)
        coVerify(exactly = 0) { paymentRepository.completeSettlement(any(), any(), any(), any()) }
    }

    @Test
    fun `a PROCESSING payment with no tracked booking obligation is never settled by re-drive`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.PROCESSING)

        val result = redriveActivities(pending = false).submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.PROCESSING)
        coVerify(exactly = 0) { settlementPort.settle(any(), any()) }
    }

    private fun redriveActivities(pending: Boolean, schemeSubmissionEnabled: Boolean = true) = TestableActivities(
        paymentRepository,
        screeningPort,
        amlCasePort,
        fraudScoringPort,
        schemeGatewayPort,
        settlementPort,
        clock = clock,
        metrics = metrics,
        schemeSubmissionEnabled = schemeSubmissionEnabled,
        bookingQuery = object : SepaBookingQuery {
            override suspend fun bookingAgeSnapshot() = SepaBookingAgeSnapshot(null, 0)
            override suspend fun pendingBookingDueAt(paymentId: UUID) = if (pending) DUE_AT else null
        },
    )

    @Test
    fun `submitToScheme rejects with the mapped reason on scheme reject (RJCT)`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = false, reasonCode = "AC04")

        val result = activities.submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.REJECTED)
        coVerify {
            paymentRepository.update(
                match {
                    it.status == SepaPaymentStatus.REJECTED &&
                        it.rejectReason == SepaRejectReason.BENEFICIARY_ACCOUNT_CLOSED
                },
                any(),
            )
        }
        verify(exactly = 1) { paymentLimits.settle(any(), PaymentLimitSettlement.RELEASE) }
    }

    @Test
    fun `submitToScheme holds at VALIDATED when the gateway is unavailable (fail closed)`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        coEvery { schemeGatewayPort.submit(any()) } throws
            SchemeGatewayUnavailableException(RuntimeException("gateway down"))

        val result = activities.submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.VALIDATED)
        coVerify(exactly = 0) { paymentRepository.update(any(), any()) }
        verify(exactly = 0) { paymentLimits.settle(any(), any()) }
    }

    private fun checkedActivities(
        standing: StandingAnswers,
        dispatch: InMemorySchemeDispatch = InMemorySchemeDispatch(paymentRepository),
        progress: ActivityProgress = FIRST_ATTEMPT,
        rejectedNotice: PaymentRejectedNoticePort = PaymentRejectedNoticePort {},
    ) = TestableActivities(
        paymentRepository, screeningPort, amlCasePort, fraudScoringPort, schemeGatewayPort, settlementPort,
        Clock.systemUTC(), metrics, schemeSubmissionEnabled = true,
        schemeDispatch = dispatch, debtorStanding = standing.check(), progress = progress,
        rejectedNotice = rejectedNotice,
        paymentLimits = paymentLimits,
    )

    @Test
    fun `a debtor standing refusal releases the reservation an earlier attempt may have kept`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { paymentRepository.findById(paymentId) } returns validated
        val standing = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }

        checkedActivities(standing).submitToScheme(paymentId)

        verify(exactly = 1) { paymentLimits.settle(any(), PaymentLimitSettlement.RELEASE) }
        verify(exactly = 0) { paymentLimits.reserve(any()) }
    }

    @Test
    fun `submitToScheme rejects before the claim when the debtor account may not be debited`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        val dispatch = InMemorySchemeDispatch(paymentRepository)
        val standing = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }

        val result = checkedActivities(standing, dispatch).submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.REJECTED)
        assertThat(dispatch.current.claimedAt).isNull()
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { settlementPort.settle(any(), any()) }
        coVerify(exactly = 1) {
            paymentRepository.update(
                match { it.rejectReason == SepaRejectReason.DEBTOR_ACCOUNT_BLOCKED },
                match { "reason" !in it.payload && "DEBTOR" !in it.payload },
            )
        }
    }

    @Test
    fun `submitToScheme hands over the notice only for a rejection, and again when it is repeated`() {
        val told = mutableListOf<UUID>()
        val refused = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }
        val waiting = StandingAnswers { AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN) }

        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        assertThatThrownBy { checkedActivities(waiting, rejectedNotice = { told += it }).submitToScheme(paymentId) }
            .isInstanceOf(ApplicationFailure::class.java)
        assertThat(told).isEmpty()

        checkedActivities(refused, rejectedNotice = { told += it }).submitToScheme(paymentId)
        assertThat(told).containsExactly(paymentId)

        // The attempt that rejected the payment ended before it could hand the notice over.
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.REJECTED)
        checkedActivities(refused, rejectedNotice = { told += it }).submitToScheme(paymentId)
        assertThat(told).containsExactly(paymentId, paymentId)
    }

    @Test
    fun `a notice that cannot be handed over does not change the rejection`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        val refused = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }

        val result = checkedActivities(refused, rejectedNotice = { error("synthetic outage") })
            .submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.REJECTED)
    }

    @Test
    fun `submitToScheme fails with its own delay and changes nothing without a standing answer`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        val dispatch = InMemorySchemeDispatch(paymentRepository)
        val standing = StandingAnswers { AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN) }

        assertThatThrownBy { checkedActivities(standing, dispatch).submitToScheme(paymentId) }
            .isInstanceOfSatisfying(ApplicationFailure::class.java) {
                assertThat(it.nextRetryDelay).isEqualTo(Duration.ofMinutes(1))
            }

        assertThat(dispatch.current.claimedAt).isNull()
        assertThat(standing.givenUp).isZero()
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { paymentRepository.update(any(), any()) }
    }

    @Test
    fun `submitToScheme ends the payment as a technical failure when no further attempt can follow`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        val limit = Duration.ofMinutes(10)
        val lastByCount = ActivityProgress(DebtorStandingRetry.MAX_ATTEMPTS, Duration.ofMinutes(7), limit)
        val lastByDeadline = ActivityProgress(attempt = 1, elapsed = Duration.ofMinutes(9), limit = limit)

        for (progress in listOf(lastByCount, lastByDeadline)) {
            val dispatch = InMemorySchemeDispatch(paymentRepository)
            val standing = StandingAnswers { AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN) }

            val result = checkedActivities(standing, dispatch, progress).submitToScheme(paymentId)

            assertThat(result).isEqualTo(SepaPaymentStatus.REJECTED)
            assertThat(dispatch.current.claimedAt).isNull()
            assertThat(standing.givenUp).isEqualTo(1)
        }
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 2) {
            paymentRepository.update(match { it.rejectReason == SepaRejectReason.TECHNICAL_ERROR }, any())
        }
    }

    @Test
    fun `submitToScheme does not ask for the standing of a payment that is already claimed`() {
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        val dispatch = InMemorySchemeDispatch(paymentRepository)
        dispatch.current = dispatch.current.copy(claimedAt = Instant.now())
        val standing = StandingAnswers { AccountStandingLookup.Known(mayDebit = false) }

        val result = checkedActivities(standing, dispatch).submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.VALIDATED)
        assertThat(standing.lookups).isZero()
        coVerify(exactly = 0) { paymentRepository.update(any(), any()) }
    }

    @Test
    fun `submitToScheme is a no-op when the pilot flag is off`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        val flagOff = TestableActivities(
            paymentRepository,
            screeningPort,
            amlCasePort,
            fraudScoringPort,
            schemeGatewayPort,
            settlementPort,
            clock = clock,
            metrics = metrics,
            schemeSubmissionEnabled = false,
        )
        coEvery { paymentRepository.findById(paymentId) } returns validated

        val result = flagOff.submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.VALIDATED)
        coVerify(exactly = 0) { schemeGatewayPort.submit(any()) }
        coVerify(exactly = 0) { paymentRepository.update(any(), any()) }
    }

    @Test
    fun `accepted booking write completes before the settlement provider is called`() {
        var acceptedCommitReturned = false
        val writes = object : com.openbank.sepa.application.port.out.SepaBookingWrites {
            override suspend fun acceptForBooking(
                payment: SepaPayment,
                outbox: SepaPaymentOutboxMessage,
                dueAt: Instant,
            ): SepaPayment {
                val stored = paymentRepository.update(payment, outbox)
                acceptedCommitReturned = true
                return stored
            }
        }
        val tested = TestableActivities(
            paymentRepository, screeningPort, amlCasePort, fraudScoringPort, schemeGatewayPort, settlementPort,
            clock = clock, metrics = metrics, schemeSubmissionEnabled = true, bookingWrites = writes,
        )
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(accepted = true, reasonCode = null)
        coEvery { settlementPort.settle(any(), any()) } answers {
            assertThat(acceptedCommitReturned).isTrue()
            SettlementOutcome(settled = false, transactionId = null)
        }
        assertThat(tested.submitToScheme(paymentId)).isEqualTo(SepaPaymentStatus.PROCESSING)
        coVerify(exactly = 1) { settlementPort.settle(any(), any()) }
    }

    // --- #3914: business event time on the Temporal-path payloads -----------------------------
    //
    // These five payloads carried no time field at all, so AuditConsumer.eventTime() returned null
    // and audit_entries recorded the CONSUMER's ingest time as the business time. The assertion is
    // an EXACT expected instant against a fixed clock, never `isNotNull()` — a non-null check would
    // pass against Instant.EPOCH, and an `isNotEmpty()` on the string would pass against the
    // four-character text "null" that Jackson's asText() yields for a JSON null.

    private val fixedInstant: Instant = Instant.parse("2026-03-01T12:34:56Z")

    private fun fixedClockActivities(): SepaPaymentActivitiesImpl = TestableActivities(
        paymentRepository,
        screeningPort,
        amlCasePort,
        fraudScoringPort,
        schemeGatewayPort,
        settlementPort,
        clock = Clock.fixed(fixedInstant, ZoneOffset.UTC),
        metrics = metrics,
        schemeSubmissionEnabled = true,
    )

    @Test
    fun `validatePayment stamps occurredAt with the transition instant`() {
        val outbox: CapturingSlot<SepaPaymentOutboxMessage> = slot()
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { paymentRepository.update(any(), capture(outbox)) } answers { firstArg() }

        fixedClockActivities().validatePayment(paymentId)

        assertThat(outbox.captured.payload).contains(""""occurredAt":"$fixedInstant"""")
        val parsed = Instant.parse(
            objectMapper.readTree(outbox.captured.payload).get("occurredAt").asText(),
        )
        assertThat(parsed).isEqualTo(fixedInstant)
    }

    @Test
    fun `rejectPayment stamps occurredAt with the transition instant`() {
        val outbox: CapturingSlot<SepaPaymentOutboxMessage> = slot()
        coEvery { paymentRepository.findById(paymentId) } returns payment
        coEvery { paymentRepository.update(any(), capture(outbox)) } answers { firstArg() }

        fixedClockActivities().rejectPayment(paymentId)

        assertThat(Instant.parse(objectMapper.readTree(outbox.captured.payload).get("occurredAt").asText()))
            .isEqualTo(fixedInstant)
    }

    @Test
    fun `submitToScheme stamps occurredAt on PROCESSING and COMPLETED`() {
        val validated = payment.copy(status = SepaPaymentStatus.VALIDATED)
        val outboxes = mutableListOf<SepaPaymentOutboxMessage>()
        coEvery { paymentRepository.findById(paymentId) } returns validated
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(accepted = true, reasonCode = null)
        coEvery { paymentRepository.update(any(), capture(outboxes)) } answers { firstArg() }
        stubSettlementCompletion { outboxes.add(it) }

        val result = fixedClockActivities().submitToScheme(paymentId)

        assertThat(result).isEqualTo(SepaPaymentStatus.COMPLETED)
        assertThat(outboxes).hasSize(2)
        assertThat(outboxes.map { objectMapper.readTree(it.payload).get("status").asText() })
            .containsExactly("PROCESSING", "COMPLETED")
        assertThat(outboxes.map { objectMapper.readTree(it.payload).get("version").asLong() })
            .containsExactly(1, 2)
        outboxes.forEach {
            assertThat(Instant.parse(objectMapper.readTree(it.payload).get("occurredAt").asText()))
                .isEqualTo(fixedInstant)
        }
    }

    // --- #3994/#5256: audit attribution on the Temporal-path payloads -------------------------
    //
    // The fleet sweep added `sourceService` to this service's non-Temporal path (a serialised data
    // class, SepaPaymentEvents.kt) and missed these five hand-built payload strings on the SAME
    // topic. Asserting the key on the payload the PRODUCTION code actually builds is the point: a
    // test that only asserts a field on a data class cannot see a hand-built string, and a grep for
    // the quoted key cannot see a data class.

    @Test
    fun `every Temporal-path payload self-reports sepa-payment as its source service`() {
        val outboxes = mutableListOf<SepaPaymentOutboxMessage>()
        coEvery { paymentRepository.update(any(), capture(outboxes)) } answers { firstArg() }
        stubSettlementCompletion { outboxes.add(it) }

        val activities = fixedClockActivities()

        coEvery { paymentRepository.findById(paymentId) } returns payment
        activities.validatePayment(paymentId)
        activities.rejectPayment(paymentId)

        // Scheme accept -> PROCESSING + COMPLETED.
        coEvery { paymentRepository.findById(paymentId) } returns payment.copy(status = SepaPaymentStatus.VALIDATED)
        coEvery { schemeGatewayPort.submit(any()) } returns SchemeSubmissionOutcome(accepted = true, reasonCode = null)
        activities.submitToScheme(paymentId)

        // Scheme reject -> REJECTED, for another payment: one payment is submitted once.
        coEvery { schemeGatewayPort.submit(any()) } returns
            SchemeSubmissionOutcome(accepted = false, reasonCode = "AM04")
        fixedClockActivities().submitToScheme(paymentId)

        assertThat(outboxes).hasSize(EXPECTED_TEMPORAL_PAYLOADS)
        assertThat(outboxes.map { objectMapper.readTree(it.payload).get("status").asText() })
            .containsExactly("VALIDATED", "REJECTED", "PROCESSING", "COMPLETED", "REJECTED")
        assertThat(outboxes.map { objectMapper.readTree(it.payload).get("version").asLong() })
            .containsExactly(1, 1, 1, 2, 1)
        // Read the parsed JSON, not a substring: a `contains` would also pass on a key that is
        // present but nested, or on a value that merely starts with the expected text.
        assertThat(outboxes.map { objectMapper.readTree(it.payload).get("sourceService")?.asText() })
            .containsOnly("sepa-payment")
    }

    private val objectMapper = ObjectMapper()

    private companion object {
        /** validate + reject + (processing, completed) + scheme-reject. */
        const val EXPECTED_TEMPORAL_PAYLOADS = 5
    }
}

/**
 * Test double that runs the activity bodies on the calling thread via [runBlocking] instead of a
 * Vert.x duplicated context. A plain JUnit test has no Quarkus-managed Vert.x, so the production
 * `VertxContextSupport.subscribeAndAwait` would NPE on `VertxCoreRecorder.getVertx() == null`. The
 * mocked reactive ports resolve synchronously, so `runBlocking` is sufficient here.
 */
@Suppress("LongParameterList")
private class TestableActivities(
    paymentRepository: SepaPaymentRepository,
    screeningPort: SanctionsScreeningPort,
    amlCasePort: AmlCasePort,
    fraudScoringPort: FraudScoringPort,
    schemeGatewayPort: SchemeGatewayPort,
    settlementPort: SettlementPort,
    clock: Clock,
    metrics: DomainMetrics,
    schemeSubmissionEnabled: Boolean,
    bookingWrites: com.openbank.sepa.application.port.out.SepaBookingWrites =
        object : com.openbank.sepa.application.port.out.SepaBookingWrites {
            override suspend fun acceptForBooking(
                payment: SepaPayment,
                outbox: SepaPaymentOutboxMessage,
                dueAt: Instant,
            ): SepaPayment = paymentRepository.update(payment, outbox)
        },
    bookingQuery: SepaBookingQuery = object : SepaBookingQuery {
        override suspend fun bookingAgeSnapshot() = SepaBookingAgeSnapshot(null, 0)
        override suspend fun pendingBookingDueAt(paymentId: UUID): Instant? = null
    },
    schemeDispatch: InMemorySchemeDispatch = InMemorySchemeDispatch(paymentRepository),
    debtorStanding: DebtorStandingCheck = fixedStanding(mayDebit = true),
    rejectedNotice: PaymentRejectedNoticePort = PaymentRejectedNoticePort {},
    private val progress: ActivityProgress = FIRST_ATTEMPT,
    paymentLimits: PaymentLimitPort = PaymentLimitPort.Disabled,
) : SepaPaymentActivitiesImpl(
    paymentRepository,
    bookingWrites,
    bookingQuery,
    screeningPort,
    amlCasePort,
    fraudScoringPort,
    schemeGatewayPort,
    schemeDispatch,
    debtorStanding,
    rejectedNotice,
    settlementPort,
    clock,
    metrics,
    schemeSubmissionEnabled,
    paymentLimits,
) {
    override fun <T> runOnVertxContext(block: suspend () -> T): T = runBlocking { block() }
    override fun progress(): ActivityProgress = progress
}

private val FIRST_ATTEMPT = ActivityProgress(attempt = 1, elapsed = Duration.ZERO, limit = Duration.ofMinutes(10))

private val DUE_AT: Instant = Instant.parse("2026-02-27T23:30:00Z")
