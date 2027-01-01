// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.google.protobuf.util.Timestamps
import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.CustomerNotificationPort
import com.openbank.domestic.application.port.out.DomesticBookingWrites
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.FraudScoreOutcome
import com.openbank.domestic.application.port.out.FraudScoringPort
import com.openbank.domestic.application.port.out.PaymentEndMetricsPort
import com.openbank.domestic.application.port.out.PaymentFailedNoticeRetryPort
import com.openbank.domestic.application.port.out.SanctionsScreeningPort
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.domestic.application.usecase.PaymentLimitGuard
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.observability.DebtorStandingMetrics
import com.openbank.domestic.infrastructure.scheduler.AbandonedSubmissionScheduler
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.admission.UnavailableCause
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.temporal.activity.Activity
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A check that always answers "may debit", for tests about something else. */
internal fun debtorStandingCheck(
    answer: suspend () -> AccountStandingLookup = { AccountStandingLookup.Known(UUID.randomUUID(), true, null) },
): DebtorStandingCheck = DebtorStandingCheck(
    object : AccountStandingPort {
        override suspend fun debtorStanding(accountId: UUID): AccountStandingLookup = answer()
    },
    mockk(relaxed = true),
)

/** Limits switched off, for tests about something else. */
internal fun noPaymentLimits() = PaymentLimitGuard(mockk(), mockk(), enabled = false)

/** ADR-0374 D4: what `submitScheme` does about the debtor account right before it claims the dispatch. */
class DebtorStandingBeforeSubmissionTest {
    private val owner: UUID = UUID.randomUUID()
    private val mayDebit = AccountStandingLookup.Known(owner, mayDebit = true, reason = null)
    private val unavailable = AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)

    @Volatile
    private var standing: AccountStandingLookup = mayDebit

    @Volatile
    private var payment = payment()
    private var attempt = ActivityAttempt(1, null)
    private val asked = AtomicInteger()
    private val registry = SimpleMeterRegistry()

    private val repository: DomesticPaymentRepository = mockk {
        coEvery { findById(any()) } answers { payment }
        coEvery { update(any(), any()) } answers { firstArg<DomesticPayment>().also { payment = it } }
        coEvery { rejectUndispatched(any(), any()) } answers {
            check(payment.schemeDispatchedAt == null) { "claimed" }
            firstArg<DomesticPayment>().also { payment = it }
        }
        coEvery { claimSchemeDispatch(any(), any()) } answers {
            (payment.schemeDispatchedAt == null).also {
                if (it) payment = payment.copy(schemeDispatchedAt = secondArg())
            }
        }
    }
    private val bookingWrites: DomesticBookingWrites = mockk {
        coEvery { acceptForBooking(any(), any()) } answers { firstArg<DomesticPayment>().also { payment = it } }
    }
    private val events: DomesticPaymentEventPublisher = mockk {
        every { statusChangedPayload(any(), any()) } returns "{}"
    }
    private val scheme: SchemeGatewayPort = mockk {
        coEvery { submit(any()) } returns SchemeSubmissionOutcome(accepted = true, reasonCode = null)
    }
    private val notifications: CustomerNotificationPort = mockk {
        coJustRun { notifyPaymentFailed(any(), any(), any(), any(), any()) }
    }
    private val lookup: AccountLookupPort = mockk { coEvery { findPartyByAccountId(any()) } returns owner }
    private val screening: SanctionsScreeningPort = mockk {
        coEvery { screen(any(), any(), any()) } answers {
            ScreenedName(ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.CLEAR, 0.0, null))
        }
    }
    private val fraud: FraudScoringPort = mockk {
        coEvery { score(any()) } returns FraudScoreOutcome(FraudVerdict.REVIEW, 60, "v1", emptyList())
    }
    private val port = object : AccountStandingPort {
        override suspend fun debtorStanding(accountId: UUID): AccountStandingLookup {
            assertThat(accountId).isEqualTo(payment.debtorAccountId)
            asked.incrementAndGet()
            return standing
        }
    }

    private val noticeRetry: PaymentFailedNoticeRetryPort = mockk(relaxed = true)

    private val endMetrics: PaymentEndMetricsPort = mockk(relaxed = true)

    private open inner class Rail(
        standingPort: AccountStandingPort = port,
        retryPort: PaymentFailedNoticeRetryPort = noticeRetry,
    ) : DomesticPaymentActivitiesImpl(
        repository,
        bookingWrites,
        events,
        screeningPort = screening,
        amlCasePort = mockk(relaxed = true),
        fraudScoringPort = fraud,
        schemeGatewayPort = scheme,
        settlementPort = mockk(),
        accountLookupPort = lookup,
        customerNotificationPort = notifications,
        clock = Clock.systemUTC(),
        metrics = mockk(relaxed = true),
        schemeSubmissionEnabled = true,
        fraudEnforcementMetrics = mockk(relaxed = true),
        fraudEnforcementEnabled = true,
        debtorStanding = DebtorStandingCheck(
            standingPort,
            DebtorStandingMetrics().also { it.bindTo(registry) },
        ),
        noticeRetry = retryPort,
        paymentLimits = noPaymentLimits(),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    private val rail = object : Rail() {
        override fun currentAttempt(): ActivityAttempt = attempt
    }

    private fun checks(outcome: String) =
        registry.counter(DebtorStandingMetrics.CHECKS_METRIC, "rail", "DOMESTIC", "outcome", outcome).count()

    private fun givenUp() = registry.counter(DebtorStandingMetrics.GIVEN_UP_METRIC, "rail", "DOMESTIC").count()

    private fun assertNeverSent() = coVerify(exactly = 0) {
        repository.claimSchemeDispatch(any(), any())
        scheme.submit(any())
        bookingWrites.acceptForBooking(any(), any())
    }

    @Test
    fun `an account that may be debited is asked about once and the payment is sent`() {
        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.SENT_TO_CLEARING)

        assertThat(asked.get()).isEqualTo(1)
        assertThat(checks("may_debit")).isEqualTo(1.0)
        coVerify(exactly = 1) { scheme.submit(any()) }
    }

    /** Frozen, closed, dormant, not yet active and restricted accounts all answer `mayDebit: false`. */
    @ParameterizedTest
    @ValueSource(
        strings = ["ACCOUNT_FROZEN", "ACCOUNT_CLOSED", "ACCOUNT_DORMANT", "ACCOUNT_PENDING_ACTIVATION"],
    )
    fun `an account that may not be debited ends the payment unsent, and no text names the reason`(reason: String) {
        standing = AccountStandingLookup.Known(owner, mayDebit = false, reason = reason)

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertNeverSent()
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.DEBTOR_ACCOUNT_BLOCKED)
        assertThat(payment.rejectDetail).isEqualTo("debtor account may not be debited")
        assertThat(checks("may_not_debit")).isEqualTo(1.0)
        coVerify(exactly = 1) {
            repository.rejectUndispatched(any(), match { it.eventType == "domestic.payment.status-changed" })
            notifications.notifyPaymentFailed(payment.id, owner, any(), any(), "we could not complete it")
        }
    }

    @ParameterizedTest
    @CsvSource("1, 1", "2, 6")
    fun `no answer sends nothing and changes nothing, and names its own next delay`(current: Int, minutes: Long) {
        standing = unavailable
        attempt = ActivityAttempt(current, null)

        assertThatThrownBy { rail.submitScheme(payment.id) }
            .isInstanceOfSatisfying(ApplicationFailure::class.java) {
                assertThat(it.nextRetryDelay).isEqualTo(Duration.ofMinutes(minutes))
                assertThat(it.isNonRetryable).isFalse()
            }

        assertNeverSent()
        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.VALIDATED)
        assertThat(checks("unavailable")).isEqualTo(1.0)
        assertThat(givenUp()).isZero()
    }

    @Test
    fun `an account that does not exist is a refusal on the first attempt`() {
        standing = AccountStandingLookup.NoSuchAccount

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertNeverSent()
        assertThat(asked.get()).isEqualTo(1)
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.DEBTOR_ACCOUNT_BLOCKED)
        assertThat(checks("may_not_debit")).isEqualTo(1.0)
    }

    /** [left]: seconds of the activity's ten minutes left when the attempt started. No delay: it is the last one. */
    @ParameterizedTest(name = "attempt {0} with {1}s left waits {2}s")
    @CsvSource(
        "1, 600, 60",
        "2, 540, 360",
        // The worker was away for three minutes: the planned six would end after the deadline.
        "2, 360, 240",
        "1, 170, 50",
        "1, 125,",
        "2, 60,",
        "3, 180,",
    )
    fun `a delay never ends after the activity's own deadline`(number: Int, left: Long, delay: Long?) {
        assertThat(DebtorStandingRetry.nextDelay(ActivityAttempt(number, Duration.ofSeconds(left))))
            .isEqualTo(delay?.let(Duration::ofSeconds))
    }

    @Test
    fun `without time for another attempt the payment ends now, not VALIDATED for ever`() {
        standing = unavailable
        attempt = ActivityAttempt(2, Duration.ofSeconds(30))

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertNeverSent()
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertThat(givenUp()).isEqualTo(1.0)
    }

    @Test
    fun `the last attempt without an answer ends the payment as a technical failure`() {
        standing = unavailable
        attempt = ActivityAttempt(DebtorStandingRetry.MAX_ATTEMPTS, null)

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertNeverSent()
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertThat(givenUp()).isEqualTo(1.0)
        coVerify(exactly = 1) {
            notifications.notifyPaymentFailed(payment.id, owner, any(), any(), "of a technical problem")
        }
    }

    /** Waits out the real eight-second limit. */
    @Test
    fun `a lookup that hangs is no answer`() {
        val hanging = object : AccountStandingPort {
            override suspend fun debtorStanding(accountId: UUID): AccountStandingLookup = awaitCancellation()
        }

        assertThatThrownBy { Rail(hanging).submitScheme(payment.id) }.isInstanceOf(ApplicationFailure::class.java)

        assertNeverSent()
        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.VALIDATED)
    }

    @Test
    fun `a payment already claimed for dispatch is never refused, and its debtor is not asked about`() {
        payment = payment.copy(schemeDispatchedAt = Instant.now())
        standing = AccountStandingLookup.Known(owner, mayDebit = false, reason = "ACCOUNT_FROZEN")
        attempt = ActivityAttempt(DebtorStandingRetry.MAX_ATTEMPTS, null)

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.VALIDATED)

        assertThat(asked.get()).isZero()
        coVerify(exactly = 0) {
            repository.rejectUndispatched(any(), any())
            scheme.submit(any())
        }
    }

    // ─── Through the real workflow, admission chain off ─────────────────────────

    private fun <T> withWorkflow(block: (TestWorkflowEnvironment, DomesticPaymentWorkflow) -> T): T =
        TestWorkflowEnvironment.newInstance().use { env ->
            val worker = env.newWorker(TASK_QUEUE)
            worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(Rail())
            env.start()
            block(
                env,
                env.workflowClient.newWorkflowStub(
                    DomesticPaymentWorkflow::class.java,
                    WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).build(),
                ),
            )
        }

    @Test
    fun `an account frozen between creation and submission stops the payment`() {
        payment = payment.copy(status = DomesticPaymentStatus.RECEIVED)
        coEvery { fraud.score(any()) } answers {
            standing = AccountStandingLookup.Known(owner, mayDebit = false, reason = "ACCOUNT_FROZEN")
            FraudScoreOutcome(FraudVerdict.ALLOW, 1, "v1", emptyList())
        }

        val result = withWorkflow { _, workflow -> workflow.process(payment.id) }

        assertThat(result).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.DEBTOR_ACCOUNT_BLOCKED)
        assertNeverSent()
    }

    @Test
    fun `a payment released from a fraud hold is checked at its release`() {
        payment = payment.copy(status = DomesticPaymentStatus.RECEIVED)

        val result = withWorkflow { env, workflow ->
            val run = WorkflowStub.fromTyped(workflow)
            run.start(payment.id)
            env.sleep(Duration.ofHours(1))
            assertThat(asked.get()).describedAs("nothing is asked while the payment is held").isZero()
            standing = AccountStandingLookup.Known(owner, mayDebit = false, reason = "ACCOUNT_FROZEN")
            workflow.resolveFraudHold(FraudReviewDecision.RELEASE, fraudReviewCaseKey(payment.id))
            run.getResult(DomesticPaymentStatus::class.java)
        }

        assertThat(result).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(asked.get()).isEqualTo(1)
        assertNeverSent()
    }

    /** The attempt number comes from Temporal here, so this is what proves that the last one ends the payment. */
    @Test
    fun `an outage that outlasts every attempt ends the payment instead of failing the run`() {
        payment = payment.copy(status = DomesticPaymentStatus.RECEIVED)
        coEvery { fraud.score(any()) } returns FraudScoreOutcome(FraudVerdict.ALLOW, 1, "v1", emptyList())
        standing = unavailable

        val result = withWorkflow { _, workflow -> workflow.process(payment.id) }

        assertThat(result).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertThat(asked.get()).isEqualTo(DebtorStandingRetry.MAX_ATTEMPTS)
        assertNeverSent()
    }

    @Test
    fun `a notice for an account that does not exist ends without a retry`() {
        payment = payment.copy(status = DomesticPaymentStatus.REJECTED)
        coEvery { lookup.findPartyByAccountId(any()) } returns null
        val notices = object : PaymentFailedNoticeActivitiesImpl(repository, lookup, port, notifications, endMetrics) {
            override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
        }

        standing = unavailable
        assertThatThrownBy { notices.sendPaymentFailedNotice(payment.id) }.isInstanceOf(ApplicationFailure::class.java)
        standing = AccountStandingLookup.NoSuchAccount
        notices.sendPaymentFailedNotice(payment.id)

        coVerify(exactly = 0) { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) }
    }

    /** The server gives up when the next attempt would start after the deadline, so up to one interval early. */
    @Test
    fun `a notice nobody could be named for is given up after seven days and counted`() {
        payment = payment.copy(status = DomesticPaymentStatus.REJECTED)
        coEvery { lookup.findPartyByAccountId(any()) } returns null
        standing = unavailable

        val waited = generateSequence { runUntilGivenUp() }.take(MAX_RUNS)
            .firstOrNull { !reachedTheBound(it) }
            ?.let(::timeUntilFirstActivityEnded)

        assertThat(waited).isBetween(Duration.ofDays(7).minusMinutes(10), Duration.ofDays(7).plusMinutes(10))
        verify(exactly = 1) { endMetrics.recordNoticeGivenUp() }
        coVerify(exactly = 0) { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) }
    }

    /** One notice run to its end. The attempts are bounded, so a run that never gives up fails the test in seconds. */
    private fun runUntilGivenUp(): List<HistoryEvent> = TestWorkflowEnvironment.newInstance().use { env ->
        clearMocks(endMetrics, answers = false)
        val worker = env.newWorker(PaymentFailedNoticeRun.queue(TASK_QUEUE))
        worker.registerWorkflowImplementationTypes(PaymentFailedNoticeWorkflowImpl::class.java)
        worker.registerActivitiesImplementations(
            object : PaymentFailedNoticeActivitiesImpl(repository, lookup, port, notifications, endMetrics) {
                override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }

                override fun sendPaymentFailedNotice(paymentId: UUID) {
                    if (Activity.getExecutionContext().info.attempt > MORE_ATTEMPTS_THAN_SEVEN_DAYS_HOLD) {
                        throw ApplicationFailure.newNonRetryableFailure("still retried after seven days", NOT_GIVEN_UP)
                    }
                    super.sendPaymentFailedNotice(paymentId)
                }
            },
        )
        env.start()
        TemporalPaymentFailedNoticeRetry(env.workflowClient, TASK_QUEUE).schedule(payment.id)
        val workflowId = PaymentFailedNoticeRun.workflowId(payment.id)
        env.workflowClient.newUntypedWorkflowStub(workflowId).getResult(2, TimeUnit.MINUTES, Void::class.java)
        env.workflowClient.fetchHistory(workflowId).events
    }

    /**
     * The Temporal test server (1.25.1, `TestServiceRetryState`) reads a deadline that falls on a whole second as
     * no deadline and retries without end. Its clock counts milliseconds, so that is about one run in a thousand.
     * A run that reached the bound is therefore repeated; a workflow without the limit reaches it every time. The
     * repeat can go once the test server compares the whole deadline; the bound on the attempts stays useful.
     */
    private fun reachedTheBound(history: List<HistoryEvent>): Boolean = history.any {
        it.activityTaskFailedEventAttributes.failure.applicationFailureInfo.type == NOT_GIVEN_UP
    }

    /**
     * Read from the recorded events, not from `env.currentTimeMillis()` after the run: until the client has seen
     * the result the test server skips time, and it may already have jumped to the next timer left in its queue,
     * the unused seven-day timeout of the counting activity.
     */
    private fun timeUntilFirstActivityEnded(history: List<HistoryEvent>): Duration {
        val scheduled = history.first { it.hasActivityTaskScheduledEventAttributes() }
        val ended = history.first {
            it.activityTaskFailedEventAttributes.scheduledEventId == scheduled.eventId ||
                it.activityTaskTimedOutEventAttributes.scheduledEventId == scheduled.eventId
        }
        return Duration.ofMillis(Timestamps.toMillis(ended.eventTime) - Timestamps.toMillis(scheduled.eventTime))
    }

    /** [attempt] stays at the first one here, so the activity never ends the payment itself and the run fails. */
    @Test
    fun `a payment whose run failed before it was sent is rejected by the sweep, an open run is left alone`() {
        payment = payment.copy(status = DomesticPaymentStatus.RECEIVED)
        coEvery { fraud.score(any()) } returns FraudScoreOutcome(FraudVerdict.ALLOW, 1, "v1", emptyList())
        coEvery { repository.findUnsentValidated(any(), any()) } answers { listOf(payment.id) }
        coJustRun { repository.markRunChecked(any(), any()) }
        standing = unavailable

        TestWorkflowEnvironment.newInstance().use { env ->
            val sweep = AbandonedSubmissionScheduler(
                repository,
                rail,
                env.workflowClient,
                endMetrics,
                mockk(relaxed = true),
                Clock.systemUTC(),
                TASK_QUEUE,
                submissionEnabled = true,
            )
            val worker = env.newWorker(TASK_QUEUE)
            worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(rail)
            DomesticPaymentRuns(env.workflowClient, TASK_QUEUE).start(payment.id, chainOn = false)
            val validated = payment.copy(status = DomesticPaymentStatus.VALIDATED)
            payment = validated
            runBlocking { sweep.sweep() }
            assertThat(payment).isEqualTo(validated)
            payment = payment.copy(status = DomesticPaymentStatus.RECEIVED)

            env.start()
            assertThatThrownBy {
                env.workflowClient.newUntypedWorkflowStub(domesticPaymentWorkflowId(payment.id))
                    .getResult(DomesticPaymentStatus::class.java)
            }.isInstanceOf(WorkflowFailedException::class.java)
            assertThat(payment.status).isEqualTo(DomesticPaymentStatus.VALIDATED)

            val claimed = payment.copy(schemeDispatchedAt = Instant.now())
            payment = claimed
            runBlocking { sweep.sweep() }
            assertThat(payment).isEqualTo(claimed)

            payment = payment.copy(schemeDispatchedAt = null)
            runBlocking { sweep.sweep() }
        }

        assertNeverSent()
        assertThat(payment.status).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        verify(exactly = 1) { endMetrics.recordAbandonedRejected(FailedStep.NoObjection) }
        coVerify(exactly = 1) {
            notifications.notifyPaymentFailed(payment.id, owner, any(), any(), any())
        }
    }

    /** The owner is resolved from account-service too, so the outage that ends the payment also takes the recipient. */
    @Test
    fun `the owner is told once account-service is back, although nobody could be resolved at the rejection`() {
        payment = payment.copy(status = DomesticPaymentStatus.RECEIVED)
        coEvery { fraud.score(any()) } returns FraudScoreOutcome(FraudVerdict.ALLOW, 1, "v1", emptyList())
        coEvery { lookup.findPartyByAccountId(any()) } returns null
        standing = unavailable

        TestWorkflowEnvironment.newInstance().use { env ->
            val worker = env.newWorker(TASK_QUEUE)
            worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(
                Rail(retryPort = TemporalPaymentFailedNoticeRetry(env.workflowClient, TASK_QUEUE)),
            )
            val notices = env.newWorker(PaymentFailedNoticeRun.queue(TASK_QUEUE))
            notices.registerWorkflowImplementationTypes(PaymentFailedNoticeWorkflowImpl::class.java)
            notices.registerActivitiesImplementations(
                object : PaymentFailedNoticeActivitiesImpl(repository, lookup, port, notifications, endMetrics) {
                    override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
                },
            )
            env.start()
            val options = WorkflowOptions.newBuilder().setTaskQueue(TASK_QUEUE).build()

            val result = env.workflowClient.newWorkflowStub(DomesticPaymentWorkflow::class.java, options)
                .process(payment.id)

            assertThat(result).isEqualTo(DomesticPaymentStatus.REJECTED)
            env.sleep(Duration.ofMinutes(30))
            coVerify(exactly = 0) { notifications.notifyPaymentFailed(any(), any(), any(), any(), any()) }

            coEvery { lookup.findPartyByAccountId(any()) } returns owner
            env.workflowClient.newUntypedWorkflowStub(PaymentFailedNoticeRun.workflowId(payment.id))
                .getResult(Void::class.java)
        }

        coVerify(exactly = 1) {
            notifications.notifyPaymentFailed(payment.id, owner, any(), any(), "of a technical problem")
        }
    }

    private fun payment() = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "dom-idem-standing",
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
        endToEndId = "DOMSTANDING",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private companion object {
        const val TASK_QUEUE = "test-debtor-standing"
        const val MAX_RUNS = 3

        /** Seven days hold about 2,023 attempts: the interval doubles from two seconds up to five minutes. */
        const val MORE_ATTEMPTS_THAN_SEVEN_DAYS_HOLD = 2_100
        const val NOT_GIVEN_UP = "NotGivenUp"
    }
}
