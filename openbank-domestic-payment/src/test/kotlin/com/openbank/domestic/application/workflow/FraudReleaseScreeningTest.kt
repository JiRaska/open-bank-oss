// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.domestic.application.port.out.AmlCasePort
import com.openbank.domestic.application.port.out.DomesticBookingWrites
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.FraudScoreOutcome
import com.openbank.domestic.application.port.out.FraudScoringPort
import com.openbank.domestic.application.port.out.OpenAmlCaseCommand
import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitPort
import com.openbank.domestic.application.port.out.PaymentLimitSettlement
import com.openbank.domestic.application.port.out.SanctionsScreeningPort
import com.openbank.domestic.application.port.out.SchemeGatewayPort
import com.openbank.domestic.application.port.out.SchemeSubmissionOutcome
import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.domestic.application.port.out.ScreeningUnavailableException
import com.openbank.domestic.application.port.out.SettlementPort
import com.openbank.domestic.application.usecase.PaymentLimitGuard
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticRejectReason
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.infrastructure.kafka.KafkaDomesticPaymentEventPublisher
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningResult
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.client.WorkflowStub
import io.temporal.testing.TestWorkflowEnvironment
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** What happens to a payment between the release of its fraud hold and the scheme: real workflow and activities. */
class FraudReleaseScreeningTest {

    /** The payment's row. It spends a reservation of a delegated limit. */
    @Volatile
    private var row = payment()

    /** What sanctions-service answers for the creditor; null is no answer. */
    @Volatile
    private var creditor: ScreeningMatchStatus? = ScreeningMatchStatus.CLEAR

    private val keys = CopyOnWriteArrayList<String>()
    private val events = CopyOnWriteArrayList<OutboxMessage>()
    private val cases = CopyOnWriteArrayList<OpenAmlCaseCommand>()

    private val repository: DomesticPaymentRepository = mockk {
        coEvery { findById(any()) } answers { row }
        coEvery { update(any(), any()) } answers {
            events += secondArg<OutboxMessage>()
            firstArg<DomesticPayment>().also { row = it }
        }
        coEvery { claimSchemeDispatch(any(), any()) } answers {
            row = row.copy(schemeDispatchedAt = secondArg())
            true
        }
    }
    private val bookingWrites: DomesticBookingWrites = mockk {
        coEvery { acceptForBooking(any(), any()) } answers { firstArg<DomesticPayment>().also { row = it } }
    }
    private val screening: SanctionsScreeningPort = mockk {
        coEvery { screen(any(), any(), any()) } answers {
            keys += thirdArg<String>()
            val role = secondArg<ScreeningRole>()
            val status = if (role == ScreeningRole.CREDITOR) creditor else ScreeningMatchStatus.CLEAR
            if (status == null) throw ScreeningUnavailableException(IllegalStateException("no answer"))
            ScreenedName(ScreeningResult(firstArg(), role, status, 0.0, null), truncated = false)
        }
    }
    private val amlCases: AmlCasePort = mockk {
        coEvery { openCase(any()) } answers { cases += firstArg<OpenAmlCaseCommand>() }
    }
    private val fraud: FraudScoringPort = mockk {
        coEvery { score(any()) } returns FraudScoreOutcome(FraudVerdict.REVIEW, 60, "v1", emptyList())
    }
    private val scheme: SchemeGatewayPort = mockk {
        coEvery { submit(any()) } returns SchemeSubmissionOutcome(accepted = false, reasonCode = "AM04")
    }
    private val settlement: SettlementPort = mockk()

    /** The payment limits are on. Nothing is reserved yet when a payment is rejected after its release. */
    private val limits: PaymentLimitPort = mockk {
        coEvery { reserve(any()) } returns PaymentLimitAnswer.RESERVED
        coEvery { release(any()) } returns PaymentLimitSettlement.NONE
    }
    private val json: ObjectMapper = jacksonObjectMapper().findAndRegisterModules()

    private val rail = object : DomesticPaymentActivitiesImpl(
        paymentRepository = repository,
        bookingWrites = bookingWrites,
        eventPublisher = KafkaDomesticPaymentEventPublisher(mockk(), json, Clock.systemUTC()),
        screeningPort = screening,
        amlCasePort = amlCases,
        fraudScoringPort = fraud,
        schemeGatewayPort = scheme,
        settlementPort = settlement,
        accountLookupPort = mockk(relaxed = true),
        customerNotificationPort = mockk(relaxed = true),
        clock = Clock.systemUTC(),
        metrics = mockk(relaxed = true),
        schemeSubmissionEnabled = true,
        fraudEnforcementMetrics = mockk(relaxed = true),
        fraudEnforcementEnabled = true,
        debtorStanding = debtorStandingCheck(),
        noticeRetry = mockk(relaxed = true),
        paymentLimits = PaymentLimitGuard(limits, mockk(relaxed = true), enabled = true),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    @Test
    fun `both names are screened again under new keys, and a clear payment goes to the scheme once`() {
        releaseAfterHold { }

        assertThat(keys).hasSize(4).doesNotHaveDuplicates()
        assertThat(keys.take(2)).containsExactly("${row.id}:debtor", "${row.id}:creditor")
        assertThat(keys.drop(2)).allMatch { it.startsWith("${row.id}:") && it.length <= KEY_COLUMN }
        assertThat(keys.drop(2).map { it.substringAfterLast(':') }).containsExactly("debtor", "creditor")
        coVerify(exactly = 1) {
            limits.reserve(any())
            scheme.submit(any())
        }
    }

    @Test
    fun `a hit rejects the payment, and the event gives its reservation back`() {
        val result = releaseAfterHold { creditor = ScreeningMatchStatus.HIT }

        assertThat(result).isEqualTo(DomesticPaymentStatus.REJECTED)
        assertThat(row.rejectReason).isEqualTo(DomesticRejectReason.SANCTIONS_HIT)
        assertNothingMoved()
        assertThat(cases.map { it.alertCode }).contains("SANCTIONS_HIT")
        // delegation-service gives a reservation back on exactly this: REJECTED, naming the reservation.
        val last: Map<String, Any?> = json.readValue(events.last().payload)
        assertThat(events.last().eventType).isEqualTo("domestic.payment.status-changed")
        assertThat(last).containsEntry("newStatus", "REJECTED")
            .containsEntry("reservationId", row.reservationId.toString())
            .containsEntry("delegationId", row.delegationId.toString())
    }

    @Test
    fun `a review leaves the payment unsent with a case, and its reservation stays with it`() {
        val reservation = row.reservationId

        val result = releaseAfterHold { creditor = ScreeningMatchStatus.POTENTIAL_HIT }

        assertThat(result).isEqualTo(DomesticPaymentStatus.VALIDATED)
        assertThat(row.status).isEqualTo(DomesticPaymentStatus.VALIDATED)
        assertNothingMoved()
        assertThat(cases.map { it.alertCode }).contains("SANCTIONS_HIT")
        assertThat(row.reservationId).isEqualTo(reservation)
        assertThat(events.map { it.payload }).noneMatch { it.contains("\"newStatus\":\"REJECTED\"") }
    }

    @Test
    fun `without an answer the payment is asked about again and then stays unsent with a case`() {
        val result = releaseAfterHold { creditor = null }

        assertThat(result).isEqualTo(DomesticPaymentStatus.VALIDATED)
        assertNothingMoved()
        assertThat(cases.map { it.alertCode }).contains("SCREENING_UNAVAILABLE")
        val afterRelease = keys.drop(2).filter { it.endsWith(":creditor") }
        assertThat(afterRelease).hasSize(1 + ReleaseScreeningPolicy.MAX_REPEATS).doesNotHaveDuplicates()
        // All repeats name one case.
        assertThat(
            cases.filter {
                it.alertCode == "SCREENING_UNAVAILABLE"
            }.map { it.idempotencyKey }.toSet(),
        ).hasSize(1)
    }

    /** aml-service answers a known key with the case it has, whatever became of that case. */
    @Test
    fun `the case after a release has a key that no earlier case of the payment has`() {
        for (answer in listOf(null, ScreeningMatchStatus.POTENTIAL_HIT, ScreeningMatchStatus.HIT)) {
            row = payment()
            cases.clear()
            creditor = ScreeningMatchStatus.CLEAR
            releaseAfterHold { creditor = answer }

            val case = cases.last()
            assertThat(case.idempotencyKey).describedAs("$answer")
                .startsWith("aml-${row.id}-${case.alertCode}-release-")
                .hasSizeLessThanOrEqualTo(CASE_KEY_COLUMN)
        }
    }

    @Test
    fun `a payment whose case cannot be opened stays unsent`() {
        coEvery { amlCases.openCase(any()) } throws IllegalStateException("no aml-service")

        for (answer in listOf(null, ScreeningMatchStatus.POTENTIAL_HIT)) {
            row = payment()
            creditor = ScreeningMatchStatus.CLEAR
            assertThat(releaseAfterHold { creditor = answer }).isEqualTo(DomesticPaymentStatus.VALIDATED)
            assertThat(row.status).isEqualTo(DomesticPaymentStatus.VALIDATED)
            assertNothingMoved()
        }
    }

    @Test
    fun `an answer that comes back within the repeats lets the payment go on`() {
        releaseAfterHold(afterRelease = { env ->
            env.sleep(ReleaseScreeningPolicy.REPEAT_INTERVAL.dividedBy(2))
            assertNothingMoved()
            creditor = ScreeningMatchStatus.CLEAR
        }) { creditor = null }

        coVerify(exactly = 1) { scheme.submit(any()) }
    }

    @Test
    fun `a retried attempt screens under the same keys`() {
        var failed = false
        releaseAfterHold {
            coEvery { screening.screen(any(), ScreeningRole.CREDITOR, any()) } answers {
                keys += thirdArg<String>()
                if (!failed) {
                    failed = true
                    error("the connection broke")
                }
                ScreenedName(ScreeningResult(firstArg(), secondArg(), ScreeningMatchStatus.CLEAR, 0.0, null), false)
            }
        }

        val attempts = keys.drop(2).chunked(2)
        assertThat(attempts).hasSize(2)
        assertThat(attempts[1]).isEqualTo(attempts[0])
        coVerify(exactly = 1) { scheme.submit(any()) }
    }

    @Test
    fun `a payment cancelled while it was held is neither screened nor sent`() {
        val result = releaseAfterHold { row = row.copy(status = DomesticPaymentStatus.CANCELLED) }

        assertThat(result).isEqualTo(DomesticPaymentStatus.CANCELLED)
        assertThat(keys).hasSize(2)
        assertNothingMoved()
    }

    private fun assertNothingMoved() {
        coVerify(exactly = 0) {
            limits.reserve(any())
            repository.claimSchemeDispatch(any(), any())
            scheme.submit(any())
            bookingWrites.acceptForBooking(any(), any())
            settlement.settle(any())
        }
    }

    /** Runs the payment into its fraud hold, applies [duringHold], and releases it. */
    private fun releaseAfterHold(
        afterRelease: (TestWorkflowEnvironment) -> Unit = {},
        duringHold: () -> Unit,
    ): DomesticPaymentStatus = TestWorkflowEnvironment.newInstance().use { env ->
        val worker = env.newWorker(QUEUE)
        worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
        worker.registerActivitiesImplementations(rail)
        env.start()
        DomesticPaymentRuns(env.workflowClient, QUEUE).start(row.id, chainOn = false)
        val run: WorkflowStub = env.workflowClient.newUntypedWorkflowStub(domesticPaymentWorkflowId(row.id))
        env.sleep(Duration.ofHours(1))
        assertThat(row.status).describedAs("held by the fraud gate").isEqualTo(DomesticPaymentStatus.VALIDATED)
        duringHold()
        run.signal("resolveFraudHold", FraudReviewDecision.RELEASE, fraudReviewCaseKey(row.id))
        afterRelease(env)
        val result = run.getResult(DomesticPaymentStatus::class.java)
        val recorded = env.workflowClient.fetchHistory(domesticPaymentWorkflowId(row.id)).events
        assertThat(recorded.count(HistoryEvent::hasMarkerRecordedEventAttributes)).isEqualTo(2)
        result
    }

    private fun payment() = DomesticPayment(
        id = UUID.randomUUID(),
        idempotencyKey = "dom-idem-release",
        status = DomesticPaymentStatus.RECEIVED,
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
        endToEndId = "DOMRELEASE",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
        initiatedByPartyId = UUID.randomUUID(),
        delegationId = UUID.randomUUID(),
        reservationId = UUID.randomUUID(),
    )

    private companion object {
        const val QUEUE = "test-fraud-release"

        /** `sanctions_checks.idempotency_key` of sanctions-service. */
        const val KEY_COLUMN = 255

        /** `aml_cases.idempotency_key` of aml-service. */
        const val CASE_KEY_COLUMN = 128
    }
}
