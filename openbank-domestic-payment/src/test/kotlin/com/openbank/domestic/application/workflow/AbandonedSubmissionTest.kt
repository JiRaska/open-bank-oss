// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.CustomerNotificationPort
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.FraudEnforcementMetricsPort
import com.openbank.domestic.application.port.out.PaymentEndMetricsPort
import com.openbank.domestic.application.port.out.PaymentFailedNoticeRetryPort
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.application.port.out.mayTellOwner
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.scheduler.AbandonedSubmissionScheduler
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
import io.temporal.api.failure.v1.Failure
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.api.history.v1.WorkflowExecutionFailedEventAttributes
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowFailedException
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** How a payment ends whose run failed before it was sent, and who is told about a rejection at all. */
class AbandonedSubmissionTest {
    private val owner: UUID = UUID.randomUUID()

    @Volatile
    private var payment = payment()

    private val repository: DomesticPaymentRepository = mockk {
        coEvery { findById(any()) } answers { payment }
        coEvery { findUnsentValidated(any(), any()) } answers { listOf(payment.id) }
        coJustRun { markRunChecked(any(), any()) }
        coEvery { claimSchemeDispatch(any(), any()) } returns true
        coEvery { update(any(), any()) } answers { firstArg<DomesticPayment>().also { payment = it } }
        coEvery { rejectUndispatched(any(), any()) } answers { firstArg<DomesticPayment>().also { payment = it } }
    }
    private val events: DomesticPaymentEventPublisher = mockk {
        every { statusChangedPayload(any(), any()) } returns "{}"
    }
    private val scheme: SchemeGatewayPort = mockk()
    private val lookup: AccountLookupPort = mockk { coEvery { findPartyByAccountId(any()) } returns owner }
    private val notifications: CustomerNotificationPort = mockk {
        coJustRun { notifyPaymentFailed(any(), any(), any(), any(), any()) }
    }
    private val noticeRetry: PaymentFailedNoticeRetryPort = mockk(relaxed = true)
    private val fraudMetrics: FraudEnforcementMetricsPort = mockk(relaxed = true)
    private val endMetrics: PaymentEndMetricsPort = mockk(relaxed = true)

    private val rail = object : DomesticPaymentActivitiesImpl(
        paymentRepository = repository,
        bookingWrites = mockk(),
        eventPublisher = events,
        screeningPort = mockk(),
        amlCasePort = mockk(relaxed = true),
        fraudScoringPort = mockk(),
        schemeGatewayPort = scheme,
        settlementPort = mockk(),
        accountLookupPort = lookup,
        customerNotificationPort = notifications,
        clock = Clock.systemUTC(),
        metrics = mockk(relaxed = true),
        schemeSubmissionEnabled = true,
        fraudEnforcementMetrics = fraudMetrics,
        fraudEnforcementEnabled = true,
        debtorStanding = debtorStandingCheck(),
        noticeRetry = noticeRetry,
        paymentLimits = noPaymentLimits(),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    private val notices = object : PaymentFailedNoticeActivitiesImpl(
        payments = repository,
        accounts = lookup,
        standing = mockk(),
        notifications = notifications,
        metrics = endMetrics,
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    /**
     * The steps of a run, of which [failing] fails for good; [screening] and [gate] choose the way
     * there, and [release] ends a hold.
     */
    private class Steps(
        private val failing: String,
        private val screening: ScreeningDecision,
        private val gate: FraudGateAction,
        val release: Boolean = false,
    ) : DomesticPaymentActivities {
        private fun step(name: String) {
            if (name == failing) throw ApplicationFailure.newNonRetryableFailure("no database", "Test")
        }

        override fun screenPayment(paymentId: UUID): ScreeningDecision = screening.also { step("ScreenPayment") }
        override fun validatePayment(paymentId: UUID) = step("ValidatePayment")
        override fun rejectPayment(paymentId: UUID) = step("RejectPayment")
        override fun shadowFraudScore(paymentId: UUID) = step("ShadowFraudScore")
        override fun fraudGate(paymentId: UUID): FraudGateAction = gate.also { step("FraudGate") }
        override fun screenReleasedPayment(paymentId: UUID): ScreeningDecision =
            ScreeningDecision.CLEAR.also { step("ScreenReleasedPayment") }
        override fun rejectForFraud(paymentId: UUID, cause: FraudRejectCause) = step("RejectForFraud")
        override fun submitScheme(paymentId: UUID): DomesticPaymentStatus =
            DomesticPaymentStatus.VALIDATED.also { step("SubmitScheme") }
        override fun settlePayment(paymentId: UUID): DomesticPaymentStatus = DomesticPaymentStatus.SETTLED
    }

    private fun sweep(client: WorkflowClient): Unit = runBlocking { scheduler(client).sweep() }

    private fun scheduler(client: WorkflowClient, domainMetrics: DomainMetrics = mockk(relaxed = true)) =
        AbandonedSubmissionScheduler(
            repository,
            rail,
            client,
            endMetrics,
            domainMetrics,
            Clock.systemUTC(),
            TASK_QUEUE,
            submissionEnabled = true,
        )

    private fun afterFailedRun(steps: Steps, block: (WorkflowClient) -> Unit) {
        TestWorkflowEnvironment.newInstance().use { env ->
            val worker = env.newWorker(TASK_QUEUE)
            worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(steps)
            env.start()
            DomesticPaymentRuns(env.workflowClient, TASK_QUEUE).start(payment.id, chainOn = false)
            if (steps.release) {
                env.sleep(Duration.ofHours(1))
                env.workflowClient.newUntypedWorkflowStub(domesticPaymentWorkflowId(payment.id))
                    .signal("resolveFraudHold", FraudReviewDecision.RELEASE, fraudReviewCaseKey(payment.id))
            }
            assertThatThrownBy {
                env.workflowClient.newUntypedWorkflowStub(domesticPaymentWorkflowId(payment.id))
                    .getResult(DomesticPaymentStatus::class.java)
            }.isInstanceOf(WorkflowFailedException::class.java)
            block(env.workflowClient)
        }
    }

    private fun assertOwnerNotTold() {
        coVerify(exactly = 0) { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { noticeRetry.schedule(any()) }
    }

    @ParameterizedTest(name = "{0} failed (screening {1}, gate {2}): {3}, step {4}, owner told {5}")
    @CsvSource(
        "ScreenPayment, CLEAR, PROCEED, TECHNICAL_ERROR, unclear, false",
        "RejectPayment, BLOCK, PROCEED, SANCTIONS_HIT, sanctions, false",
        "ValidatePayment, CLEAR, PROCEED, TECHNICAL_ERROR, technical, true",
        "FraudGate, CLEAR, REJECT, TECHNICAL_ERROR, unclear, false",
        "RejectForFraud, CLEAR, REJECT, FRAUD_SUSPECTED, fraud, false",
        "SubmitScheme, CLEAR, PROCEED, TECHNICAL_ERROR, technical, true",
    )
    fun `the step that failed decides the reason and whether the owner is told`(
        failing: String,
        screening: ScreeningDecision,
        gate: FraudGateAction,
        reason: DomesticRejectReason,
        label: String,
        told: Boolean,
    ) {
        afterFailedRun(Steps(failing, screening, gate), ::sweep)

        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(payment.rejectReason).isEqualTo(reason)
        verify(exactly = 1) { endMetrics.recordAbandonedRejected(match { it.label == label }) }
        verify(exactly = if (label == "fraud") 1 else 0) { fraudMetrics.recordRejection(FraudRejectCause.DECLINED) }
        if (told) {
            coVerify(exactly = 1) {
                notifications.notifyPaymentFailed(payment.id, owner, any(), any(), "of a technical problem")
            }
        } else {
            assertOwnerNotTold()
        }
    }

    /** Nobody answers the hold, so its 48 hours pass (skipped by the test server). */
    @Test
    fun `a fraud rejection is counted with the cause the run had recorded`() {
        afterFailedRun(Steps("RejectForFraud", ScreeningDecision.CLEAR, FraudGateAction.HOLD), ::sweep)

        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.FRAUD_SUSPECTED)
        verify(exactly = 1) { fraudMetrics.recordRejection(FraudRejectCause.HOLD_TIMED_OUT) }
        assertOwnerNotTold()
    }

    /** The screening after a released hold never ran, so no control objected and none cleared the payment either. */
    @Test
    fun `a released payment whose screening could not run is rejected unsent and nobody is told`() {
        val steps = Steps("ScreenReleasedPayment", ScreeningDecision.CLEAR, FraudGateAction.HOLD, release = true)
        afterFailedRun(steps, ::sweep)

        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertThat(payment.schemeDispatchedAt).isNull()
        verify(exactly = 1) {
            endMetrics.recordAbandonedRejected(FailedStep.Unclear("ScreenReleasedPayment"))
        }
        assertOwnerNotTold()
    }

    @Test
    fun `a run that failed outside every step, or left no failure, is unclear`() {
        val outside = HistoryEvent.newBuilder().setWorkflowExecutionFailedEventAttributes(
            WorkflowExecutionFailedEventAttributes.newBuilder().setFailure(Failure.newBuilder().setMessage("x")),
        ).build()
        val converter = DefaultDataConverter.newDefaultInstance()

        assertThat(FailedStep.of(listOf(outside), converter)).isEqualTo(FailedStep.Unclear(null))
        assertThat(FailedStep.of(emptyList(), converter)).isEqualTo(FailedStep.Unclear(null))

        assertThat(runBlocking { rail.rejectNeverSent(payment.id, FailedStep.Unclear(null)) }).isTrue()
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertOwnerNotTold()
    }

    /** The row was read unclaimed; the claim lands before the rejection is written, which then refuses. */
    @ParameterizedTest
    @ValueSource(strings = ["SubmitScheme", "RejectForFraud", "FraudGate"])
    fun `a claim that wins the race leaves the payment alone, and nothing is counted or told`(failing: String) {
        coEvery { repository.rejectUndispatched(any(), any()) } throws IllegalStateException("claimed")
        val gate = if (failing == "SubmitScheme") FraudGateAction.PROCEED else FraudGateAction.REJECT
        val before = payment

        afterFailedRun(Steps(failing, ScreeningDecision.CLEAR, gate), ::sweep)

        coVerify(exactly = 1) { repository.rejectUndispatched(any(), any()) }
        verify(exactly = 1) { endMetrics.recordAbandonedCheckFailed() }
        assertThat(payment).isEqualTo(before)
        verify(exactly = 0) {
            endMetrics.recordAbandonedRejected(any())
            fraudMetrics.recordRejection(any())
        }
        assertOwnerNotTold()
    }

    /** One payment that cannot be read must not make the whole sweep look dead. */
    @Test
    fun `a payment that cannot be settled is counted, the others get their turn and the pass is recorded`() {
        val unreadable = UUID.randomUUID()
        coEvery { repository.findUnsentValidated(any(), any()) } answers { listOf(unreadable, payment.id) }
        coEvery { repository.markRunChecked(unreadable, any()) } throws IllegalStateException("unreadable")
        val liveness: WorkflowLivenessRecorder = mockk(relaxed = true)
        val domainMetrics: DomainMetrics = mockk { every { registerWorkflowLiveness(any(), any()) } returns liveness }

        afterFailedRun(Steps("SubmitScheme", ScreeningDecision.CLEAR, FraudGateAction.PROCEED)) { client ->
            val scheduler = scheduler(client, domainMetrics)
            scheduler.onStart(StartupEvent())
            runBlocking { scheduler.sweep() }
        }

        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.REJECTED)
        verify(exactly = 1) {
            endMetrics.recordAbandonedCheckFailed()
            liveness.recordSuccess()
        }
    }

    @Test
    fun `a pass that could not read the payments at all is not recorded`() {
        coEvery { repository.findUnsentValidated(any(), any()) } throws IllegalStateException("no database")
        val liveness: WorkflowLivenessRecorder = mockk(relaxed = true)
        val domainMetrics: DomainMetrics = mockk { every { registerWorkflowLiveness(any(), any()) } returns liveness }
        val scheduler = scheduler(mockk(), domainMetrics)
        scheduler.onStart(StartupEvent())

        assertThatThrownBy { runBlocking { scheduler.sweep() } }.hasMessageContaining("no database")

        verify(exactly = 0) { liveness.recordSuccess() }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a run that an operator cancelled or terminated is left for staff`(terminated: Boolean) {
        val before = payment
        TestWorkflowEnvironment.newInstance().use { env ->
            val worker = env.newWorker(TASK_QUEUE)
            worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(Steps("none", ScreeningDecision.CLEAR, FraudGateAction.HOLD))
            env.start()
            DomesticPaymentRuns(env.workflowClient, TASK_QUEUE).start(payment.id, chainOn = false)
            val run = env.workflowClient.newUntypedWorkflowStub(domesticPaymentWorkflowId(payment.id))
            if (terminated) run.terminate("test") else run.cancel()
            assertThatThrownBy { run.getResult(DomesticPaymentStatus::class.java) }
                .isInstanceOf(WorkflowFailedException::class.java)
            sweep(env.workflowClient)
        }

        assertThat(payment).isEqualTo(before)
        coVerify(exactly = 0) { repository.rejectUndispatched(any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(DomesticPaymentStatus::class, names = ["VALIDATED"], mode = EnumSource.Mode.EXCLUDE)
    fun `a payment that is held, or in any status but VALIDATED, is never touched`(status: DomesticPaymentStatus) {
        payment = payment.copy(status = status)
        val steps = listOf(
            FailedStep.NoObjection,
            FailedStep.FraudRejection(FraudRejectCause.DECLINED),
            FailedStep.SanctionsRejection,
            FailedStep.Unclear("FraudGate"),
        )

        steps.forEach { assertThat(runBlocking { rail.rejectNeverSent(payment.id, it) }).isFalse() }

        assertThat(payment.status).isEqualTo(status)
        coVerify(exactly = 0) { repository.rejectUndispatched(any(), any()) }
    }

    // ─── Who is told about a rejection ──────────────────────────────────────────

    @Test
    fun `exactly the financial-crime reasons and their stand-in are never announced`() {
        assertThat(DomesticRejectReason.entries.filterNot(::mayTellOwner)).containsExactlyInAnyOrder(
            DomesticRejectReason.SANCTIONS_HIT,
            DomesticRejectReason.AML_HOLD,
            DomesticRejectReason.FRAUD_SUSPECTED,
            DomesticRejectReason.DECLINED,
        )
    }

    /** Staff rejected it while it waited: neither the next attempt nor an open notice run may tell the owner. */
    @ParameterizedTest
    @EnumSource(DomesticRejectReason::class, names = ["SANCTIONS_HIT", "AML_HOLD", "FRAUD_SUSPECTED"])
    fun `a payment rejected for a financial-crime reason is not announced`(reason: DomesticRejectReason) {
        payment = payment.copy(status = DomesticPaymentStatus.REJECTED, rejectReason = reason)

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)
        notices.sendPaymentFailedNotice(payment.id)

        assertOwnerNotTold()
    }

    @Test
    fun `an open notice run still tells the owner about any other reason`() {
        payment = payment.copy(
            status = DomesticPaymentStatus.REJECTED,
            rejectReason = DomesticRejectReason.TECHNICAL_ERROR,
        )

        notices.sendPaymentFailedNotice(payment.id)

        coVerify(exactly = 1) {
            notifications.notifyPaymentFailed(payment.id, owner, any(), any(), "of a technical problem")
        }
    }

    /** So that the notice run repeats it, and in the end counts it as given up, instead of ending as a success. */
    @Test
    fun `a notice that could not be handed over fails the step of the notice run`() {
        payment = payment.copy(
            status = DomesticPaymentStatus.REJECTED,
            rejectReason = DomesticRejectReason.TECHNICAL_ERROR,
        )
        coEvery { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) } throws
            IllegalStateException("no broker")

        assertThatThrownBy { notices.sendPaymentFailedNotice(payment.id) }.hasMessageContaining("no broker")
    }

    @Test
    fun `a regulatory answer of the scheme is an AML rejection and is not announced`() {
        coEvery { scheme.submit(any()) } returns SchemeSubmissionOutcome(accepted = false, reasonCode = "RR04")

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.AML_HOLD)
        assertOwnerNotTold()
    }

    private fun payment() = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "dom-idem-abandoned",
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
        endToEndId = "DOMABANDONED",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private companion object {
        const val TASK_QUEUE = "test-abandoned-submission"
    }
}
