// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.domestic.application.admission.DomesticAdmissionChain
import com.openbank.domestic.application.port.out.AccountBalancePort
import com.openbank.domestic.application.port.out.AccountStandingLookup
import com.openbank.domestic.application.port.out.AccountStandingPort
import com.openbank.domestic.application.port.out.DomesticPaymentEventPublisher
import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.application.port.out.FraudScoreOutcome
import com.openbank.domestic.application.port.out.FraudScoringPort
import com.openbank.domestic.application.port.out.PaymentAdmissionWrites
import com.openbank.domestic.domain.event.PaymentHeldEvent
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.domestic.domain.model.DomesticPaymentPriority
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.domain.model.DomesticTransferScope
import com.openbank.domestic.domain.model.HoldDecision
import com.openbank.domestic.infrastructure.client.SanctionsScreeningAdapter
import com.openbank.domestic.infrastructure.client.SanctionsServiceClient
import com.openbank.domestic.infrastructure.client.ScreenRequest
import com.openbank.domestic.infrastructure.client.ScreenResponse
import com.openbank.libs.domain.money.Money
import com.openbank.libs.fincrime.FraudVerdict
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestWorkflowEnvironment
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What admission asks sanctions-service and what it does with the list entries in the answer: the
 * real activity, chain and adapter, against the service's wire format.
 */
class AdmissionScreeningTest {

    /** The payment's row. */
    private var row = payment()
    private var failNextWrite = false
    private val keys = CopyOnWriteArrayList<String>()
    private val heldEvents = CopyOnWriteArrayList<PaymentHeldEvent>()
    private var creditorAnswer = CLEAR
    private var debtorAnswer = CLEAR
    private var fraud = FraudScoreOutcome(FraudVerdict.ALLOW, 3, "rules-1", emptyList())

    private val repository = mockk<DomesticPaymentRepository>()
    private val writes = mockk<PaymentAdmissionWrites>()
    private val publisher = mockk<DomesticPaymentEventPublisher>()
    private val client = mockk<SanctionsServiceClient>()
    private val standing = mockk<AccountStandingPort>()
    private val fraudPort = mockk<FraudScoringPort>()
    private val balance = mockk<AccountBalancePort>()

    private val activities = object : PaymentAdmissionActivitiesImpl(
        repository,
        writes,
        publisher,
        DomesticAdmissionChain(
            standing,
            SanctionsScreeningAdapter(client).also { it.self = it },
            fraudPort,
            mockk(relaxed = true),
            mockk(relaxed = true),
            true,
            Duration.ofSeconds(30),
            Clock.systemUTC(),
        ),
        balance,
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ) {
        override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
    }

    @BeforeEach
    fun setUp() {
        coEvery { repository.findById(row.id) } answers { row }
        coEvery { standing.debtorStanding(any()) } returns
            AccountStandingLookup.Known(UUID.randomUUID(), mayDebit = true, reason = null)
        coEvery { fraudPort.score(any()) } answers { fraud }
        coEvery { balance.availableBalance(any(), any()) } returns BigDecimal("1000000")
        every { publisher.statusChangedPayload(any(), any()) } returns "{}"
        every { publisher.paymentHeldPayload(capture(heldEvents)) } returns "{}"
        coEvery { writes.rememberFraudScore(any(), any()) } returns Unit
        coEvery { writes.requestNextReview(any(), any(), any(), any()) } returns true
        coEvery { writes.transition(any(), any()) } answers {
            if (failNextWrite) {
                failNextWrite = false
                error("the database is away")
            }
            firstArg<DomesticPayment>().also { row = it }
        }
        every { client.screen(any()) } answers {
            val request = firstArg<ScreenRequest>()
            keys += request.idempotencyKey
            val answer = if (request.name == row.creditorName) creditorAnswer else debtorAnswer
            Uni.createFrom().item(
                jacksonObjectMapper().readValue<ScreenResponse>(answer).copy(checkedAt = Instant.now()),
            )
        }
    }

    @Test
    fun `a retried attempt screens under the same keys and the next evaluation under new ones`() {
        failNextWrite = true
        // Fraud has no answer in the first evaluation, so the workflow asks for a second one.
        coEvery { fraudPort.score(any()) } answers {
            if (row.status == DomesticPaymentStatus.RECEIVED) fraud.copy(synthetic = true) else fraud
        }

        runWorkflow()

        assertThat(row.status).isEqualTo(DomesticPaymentStatus.VALIDATED)
        val attempts = keys.chunked(2)
        assertThat(attempts).describedAs("two attempts of the first evaluation, then the second one").hasSize(3)
        assertThat(attempts[1]).describedAs("a retried attempt").isEqualTo(attempts[0])
        assertThat(attempts[2]).describedAs("the next evaluation").doesNotContainAnyElementsOf(attempts[0])
        assertThat(keys).allMatch { it.startsWith("${row.id}:") && it.length <= KEY_COLUMN }
    }

    @Test
    fun `the chain records its admission, and answers for no payment that something else validated`() {
        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.ADMITTED)
        assertThat(row.admissionRequired).isTrue()
        assertThat(row.admittedAt).isEqualTo(row.updatedAt)
        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.ADMITTED)

        row = payment(row.id).copy(admissionRequired = true)
            .transitionTo(DomesticPaymentStatus.VALIDATED, clock = Clock.systemUTC())
        listOf<() -> Any>({ activities.admit(row.id, false) }, { activities.concludeHold(row.id) }).forEach { step ->
            assertThatThrownBy { step() }.isInstanceOfSatisfying(ApplicationFailure::class.java) {
                assertThat(it.type).isEqualTo(NOT_ADMITTED_FAILURE)
                assertThat(it.isNonRetryable).isTrue()
            }
        }
    }

    @Test
    fun `a step outside the chain decides neither a hold nor a payment that waits for admission`() {
        val rail = object : DomesticPaymentActivitiesImpl(
            paymentRepository = repository,
            bookingWrites = mockk(),
            eventPublisher = publisher,
            screeningPort = mockk(),
            amlCasePort = mockk(),
            fraudScoringPort = fraudPort,
            schemeGatewayPort = mockk(),
            settlementPort = mockk(),
            accountLookupPort = mockk(),
            customerNotificationPort = mockk(),
            clock = Clock.systemUTC(),
            metrics = mockk(relaxed = true),
            schemeSubmissionEnabled = true,
            fraudEnforcementMetrics = mockk(relaxed = true),
            fraudEnforcementEnabled = false,
            debtorStanding = debtorStandingCheck(),
            noticeRetry = mockk(relaxed = true),
            paymentLimits = mockk(),
        ) {
            override fun <T> vtx(block: suspend () -> T): T = runBlocking { block() }
        }
        val steps = listOf<(UUID) -> Any>(
            rail::validatePayment,
            rail::rejectPayment,
            { rail.rejectForFraud(it, FraudRejectCause.DECLINED) },
        )
        row = row.copy(admissionRequired = true)
        steps.forEach { step -> refused { step(row.id) } }
        row = row.transitionTo(DomesticPaymentStatus.VALIDATED, clock = Clock.systemUTC())
        refused { rail.submitScheme(row.id) }
        row = payment(row.id).transitionTo(DomesticPaymentStatus.HELD, clock = Clock.systemUTC())
        steps.drop(1).forEach { step -> refused { step(row.id) } }
    }

    private fun refused(step: () -> Any) {
        assertThatThrownBy { step() }.isInstanceOfSatisfying(ApplicationFailure::class.java) {
            assertThat(it.type).isEqualTo(AWAITS_ADMISSION_FAILURE)
            assertThat(it.isNonRetryable).isTrue()
        }
    }

    @Test
    fun `the evaluation that ends a hold screens under new keys`() {
        creditorAnswer = review(ENTRY_A)
        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.HELD_FOR_REVIEW)

        release()

        val (first, second) = keys.chunked(2)
        assertThat(second).doesNotContainAnyElementsOf(first)
    }

    @Test
    fun `the case is shown every list entry that matched`() {
        creditorAnswer = review(ENTRY_A, ENTRY_B)

        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.HELD_FOR_REVIEW)

        val shown = heldEvents.single().steps.single { it.step == "SANCTIONS" }.evidence.values.joinToString()
        assertThat(shown).contains("Entry A", "UN-1", "Entry B", "EU-2").doesNotContain(row.creditorName)
    }

    @Test
    fun `ten entries for each name, as many as the service returns, are all shown`() {
        val name = "International Trading and Shipping Company of Examples Limited"
        creditorAnswer = review(*(0..9).map { entry(it, name) }.toTypedArray())
        debtorAnswer = creditorAnswer

        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.HELD_FOR_REVIEW)

        val evidence = heldEvents.single().steps.single { it.step == "SANCTIONS" }.evidence
        for (role in listOf("debtor", "creditor")) {
            val shown = evidence.filterKeys { it.startsWith("${role}_matches_") }.values.joinToString()
            assertThat((0..9).map { "\"1000$it\" \"$name $it\" $LONG_SCORE" })
                .allSatisfy { assertThat(shown).contains(it) }
        }
    }

    @Test
    fun `a name that matches alone has the room of both`() {
        creditorAnswer = review(*(0..9).map { entry(it, "N".repeat(180)) }.toTypedArray())

        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.HELD_FOR_REVIEW)

        creditorAnswer = review(*(0..9).reversed().map { entry(it, "N".repeat(180)) }.toTypedArray())
        assertThat(release()).describedAs("the same entries in another order").isEqualTo(HoldState.RELEASED)
    }

    @Test
    fun `a decision does not cover a further list entry that the case was not shown`() {
        for (now in listOf(
            review(ENTRY_A, ENTRY_C),
            review(ENTRY_A, ENTRY_B, ENTRY_C),
            review(ENTRY_A, ENTRY_B.replace("EU-2", "EU-9")),
            review(ENTRY_A),
        )) {
            row = payment(row.id)
            creditorAnswer = review(ENTRY_A, ENTRY_B)
            activities.admit(row.id, false)
            creditorAnswer = now

            assertThat(release()).describedAs(now).isEqualTo(HoldState.WAITING)
            assertThat(row.status).isEqualTo(DomesticPaymentStatus.HELD)
        }
        coVerify(exactly = 4) { writes.requestNextReview(row.id, any(), any(), any()) }
    }

    @Test
    fun `a decision covers the same list entries in another order`() {
        creditorAnswer = review(ENTRY_A, ENTRY_B)
        activities.admit(row.id, false)
        creditorAnswer = review(ENTRY_B, ENTRY_A)

        assertThat(release()).isEqualTo(HoldState.RELEASED)
    }

    @Test
    fun `entries that cannot all be shown hold the payment and ask for no decision`() {
        val many = (1..11).map { ENTRY_A.replace("Entry A", "N$it".repeat(60)) }.toTypedArray()
        val long = ENTRY_B.replace("Entry B", "B".repeat(300))
        val unnamed = ENTRY_B.replace("\"Entry B\"", "null")
        for (answer in listOf(review(*many), review(ENTRY_A, long), review(ENTRY_A, unnamed))) {
            row = payment(row.id)
            creditorAnswer = answer
            assertThat(activities.admit(row.id, false)).describedAs(answer).isEqualTo(AdmissionAction.HELD_UNAVAILABLE)
            assertThat(row.status).isEqualTo(DomesticPaymentStatus.HELD)
        }
        assertThat(heldEvents).isEmpty()
    }

    @Test
    fun `a hit rejects, however many entries it has`() {
        creditorAnswer = TOO_MANY.replace("POTENTIAL_HIT", "HIT")
        debtorAnswer = creditorAnswer

        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.REJECTED)
    }

    @Test
    fun `a match that needs no review admits, however many entries it has`() {
        row = row.copy(transferScope = DomesticTransferScope.INTERNAL_CLIENT)
        creditorAnswer = TOO_MANY
        debtorAnswer = TOO_MANY

        assertThat(activities.admit(row.id, false)).isEqualTo(AdmissionAction.ADMITTED)
    }

    /** The case was decided as released; the hold is concluded. */
    private fun release(): HoldState {
        row = row.copy(holdDecision = HoldDecision.RELEASE)
        return activities.concludeHold(row.id)
    }

    private fun runWorkflow() {
        val rail = mockk<DomesticPaymentActivities>(relaxed = true)
        every { rail.submitScheme(any()) } returns DomesticPaymentStatus.VALIDATED
        TestWorkflowEnvironment.newInstance().use { env ->
            val worker = env.newWorker(AdmissionRun.queue(QUEUE))
            worker.registerWorkflowImplementationTypes(DomesticPaymentWorkflowImpl::class.java)
            worker.registerActivitiesImplementations(rail, activities)
            env.start()
            DomesticPaymentRuns(env.workflowClient, QUEUE).start(row.id, true)
            env.workflowClient.newUntypedWorkflowStub(domesticPaymentWorkflowId(row.id))
                .getResult(DomesticPaymentStatus::class.java)
        }
    }

    private fun payment(id: UUID = UUID.randomUUID()) = DomesticPayment(
        id = id,
        idempotencyKey = "idem",
        status = DomesticPaymentStatus.RECEIVED,
        debtorAccountId = UUID.randomUUID(),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Debtor Name",
        creditorAccountNumber = "0987654327",
        creditorBankCode = "2010",
        creditorName = "Creditor Name",
        amount = Money.of(BigDecimal("20.00"), "CZK"),
        variableSymbol = null,
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = null,
        priority = DomesticPaymentPriority.STANDARD,
        transferScope = DomesticTransferScope.EXTERNAL,
        technicalAccountCode = null,
        statementLabel = null,
        endToEndId = "DOM1",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private companion object {
        const val QUEUE = "admission-screening-test"

        /** `sanctions_checks.idempotency_key` of sanctions-service. */
        const val KEY_COLUMN = 255
        const val CLEAR = """{"status":"CLEAR","overallScore":0.0,"matches":[],"truncated":false}"""
        const val ENTRY_A = """{"listType":"UN","matchedId":"UN-1","matchedName":"Entry A","matchScore":0.8}"""
        const val ENTRY_B = """{"listType":"EU","matchedId":"EU-2","matchedName":"Entry B","matchScore":0.7}"""
        const val ENTRY_C = """{"listType":"EU","matchedId":"EU-3","matchedName":"Entry C","matchScore":0.7}"""

        const val LONG_SCORE = "0.8333333333333334"

        fun entry(number: Int, name: String) = """{"listType":"EU_CONSOLIDATED","matchedId":"1000$number",""" +
            """"matchedName":"$name $number","matchScore":$LONG_SCORE}"""

        fun review(vararg entries: String) =
            """{"status":"POTENTIAL_HIT","overallScore":0.8,"matches":[${entries.joinToString()}],"truncated":false}"""

        /** More, and longer, entries than the evidence of a case can show. */
        val TOO_MANY = review(*(0..19).map { entry(it, "N".repeat(300)) }.toTypedArray())
    }
}
