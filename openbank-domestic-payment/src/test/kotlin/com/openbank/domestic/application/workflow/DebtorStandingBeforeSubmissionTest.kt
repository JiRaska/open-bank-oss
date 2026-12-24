// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.CustomerNotificationPort
import com.openbank.domestic.application.port.out.DomesticBookingWrites
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.FraudScoreOutcome
import com.openbank.domestic.application.port.out.FraudScoringPort
import com.openbank.domestic.application.port.out.SanctionsScreeningPort
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.observability.DebtorStandingMetrics
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.admission.UnavailableCause
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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

/** ADR-0374 D4: what `submitScheme` does about the debtor account right before it claims the dispatch. */
class DebtorStandingBeforeSubmissionTest {
    private val owner: UUID = UUID.randomUUID()
    private val mayDebit = AccountStandingLookup.Known(owner, mayDebit = true, reason = null)
    private val unavailable = AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN)

    @Volatile
    private var standing: AccountStandingLookup = mayDebit

    @Volatile
    private var payment = payment()
    private var attempt = 1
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
        coJustRun { notifyPaymentFailed(any(), any(), any(), any()) }
    }
    private val lookup: AccountLookupPort = mockk { coEvery { findPartyByAccountId(any()) } returns owner }
    private val screening: SanctionsScreeningPort = mockk {
        coEvery { screen(any(), any(), any()) } answers {
            ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.CLEAR, 0.0, null)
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

    private open inner class Rail(standingPort: AccountStandingPort = port) :
        DomesticPaymentActivitiesImpl(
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
        ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    private val rail = object : Rail() {
        override fun currentAttempt(): Int = attempt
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
            notifications.notifyPaymentFailed(owner, any(), any(), "we could not complete it")
        }
    }

    @ParameterizedTest
    @CsvSource("1, 1", "2, 6")
    fun `no answer sends nothing and changes nothing, and names its own next delay`(current: Int, minutes: Long) {
        standing = unavailable
        attempt = current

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
    fun `the attempts and their delays leave time to submit inside the activity's ten minutes`() {
        val waited = (1 until DebtorStandingRetry.MAX_ATTEMPTS).map(DebtorStandingRetry::delayAfter)
            .fold(Duration.ZERO, Duration::plus)

        assertThat(waited).isBetween(Duration.ofMinutes(5), Duration.ofMinutes(8))
    }

    @Test
    fun `the last attempt without an answer ends the payment as a technical failure`() {
        standing = unavailable
        attempt = DebtorStandingRetry.MAX_ATTEMPTS

        assertThat(rail.submitScheme(payment.id)).isEqualTo(DomesticPaymentStatus.REJECTED)

        assertNeverSent()
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.TECHNICAL_ERROR)
        assertThat(givenUp()).isEqualTo(1.0)
        coVerify(exactly = 1) { notifications.notifyPaymentFailed(owner, any(), any(), "of a technical problem") }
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
        attempt = DebtorStandingRetry.MAX_ATTEMPTS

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
    }
}
