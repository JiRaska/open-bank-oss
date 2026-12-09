// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import tools.jackson.databind.ObjectMapper
import com.openbank.lending.application.port.out.DeclineReviewRepository
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.OriginationWorkflowPort
import com.openbank.lending.application.port.out.TimerArmingOutcome
import com.openbank.lending.domain.model.DeclineReview
import com.openbank.lending.domain.model.DeclineReviewDecision
import com.openbank.lending.domain.model.DeclineReviewDecisionRequest
import com.openbank.lending.domain.model.DeclineReviewStatus
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanRateIndex
import com.openbank.lending.domain.model.LoanRateTerms
import com.openbank.lending.domain.model.LoanRateType
import com.openbank.lending.infrastructure.compliance.CompliancePackGuard
import com.openbank.lending.infrastructure.compliance.OriginationConfig
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.lending.origination.OriginationState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DeclineReviewServiceTest {

    private val now = Instant.parse("2026-11-12T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val applications = mockk<LoanApplicationRepository>()
    private val reviews = mockk<DeclineReviewRepository>()
    private val events = mockk<LoanEventEmitter>()
    private val emitted = mutableListOf<LendingOutboxMessage>()
    private val saved = mutableListOf<LoanApplication>()
    private val party = UUID.randomUUID()
    private val config = DeclineReviewConfig(WINDOW_DAYS)
    private val workflow = mockk<OriginationWorkflowPort>()

    private lateinit var service: DeclineReviewService

    @BeforeEach
    fun setUp() {
        service = service(enforcePack = false)
        every { workflow.stateEntered(any(), any(), any()) } returns
            Uni.createFrom().item(TimerArmingOutcome.NOT_ARMED_NO_WORKFLOW_BACKEND)
        every { applications.withLocked<Any>(any(), any()) } answers {
            applications.findById(firstArg()).flatMap(secondArg<(LoanApplication?) -> Uni<Any>>())
        }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            emitted += firstArg<LendingOutboxMessage>()
            Uni.createFrom().item(Unit)
        }
        every { applications.save(any()) } answers {
            saved += firstArg<LoanApplication>()
            Uni.createFrom().item(firstArg<LoanApplication>())
        }
        every { reviews.insert(any()) } answers { Uni.createFrom().item(firstArg<DeclineReview>()) }
        every { reviews.loadByApplication(any()) } returns Uni.createFrom().nullItem()
    }

    private fun service(enforcePack: Boolean, floatingEnabled: Boolean = false) = DeclineReviewService(
        applications,
        reviews,
        events,
        clock,
        config,
        workflow,
        CompliancePackGuard(CompliancePackRegistry(), clock, enforcePack),
        OriginationConfig(autoApprove = false, floatingRateEnabled = floatingEnabled),
    )

    private fun declined(
        decidedBy: String? = null,
        outcome: String? = "DECLINE",
        status: OriginationState = OriginationState.DECLINED,
        engineAt: OffsetDateTime? = OffsetDateTime.ofInstant(now.minusSeconds(DAY * 2), ZoneOffset.UTC),
        owner: UUID = party,
        firstDue: LocalDate = LocalDate.parse("2026-12-01"),
        rateTerms: LoanRateTerms = LoanRateTerms.FIXED,
    ) = LoanApplication(
        partyId = owner,
        requestedAmount = Money.of(BigDecimal("100000"), "CZK"),
        nominalAnnualRate = BigDecimal("0.08"),
        termPeriods = 12,
        firstDueDate = firstDue,
        rateTerms = rateTerms,
        status = status,
        proposedBy = "edge",
        decidedBy = decidedBy,
        createdAt = OffsetDateTime.ofInstant(now.minusSeconds(DAY * 3), ZoneOffset.UTC),
        decisionOutcome = outcome,
        decisionReasons = "AFFORDABILITY_FAILED:starter-aff-dsti",
        policyVersions = "ELIGIBILITY=1,AFFORDABILITY=1",
        decidedEngineAt = engineAt,
        decisionInputHash = "a".repeat(HASH_LENGTH),
    )

    private fun stubApp(app: LoanApplication) {
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
    }

    private fun request(app: LoanApplication, owner: UUID = party): DeclineReviewResult =
        service.requestReview(app.id.value, owner).await().indefinitely()

    private fun refusalCode(block: () -> Any): String {
        val e = catchThrowable(block)
        assertThat(e).isInstanceOf(DeclineReviewRefusedException::class.java)
        return (e as DeclineReviewRefusedException).code
    }

    private fun catchThrowable(block: () -> Any): Throwable? = try {
        block()
        null
    } catch (e: DeclineReviewRefusedException) {
        e
    }

    // --- request guards -------------------------------------------------------------------------------

    @Test
    fun `an engine decline inside the window opens a REQUESTED review with the engine snapshot and one event`() {
        val app = declined().also(::stubApp)

        val result = request(app)

        assertThat(result.created).isTrue()
        assertThat(result.review.status).isEqualTo(DeclineReviewStatus.REQUESTED)
        assertThat(result.review.engineReasons).isEqualTo("AFFORDABILITY_FAILED:starter-aff-dsti")
        assertThat(result.review.policyVersions).isEqualTo("ELIGIBILITY=1,AFFORDABILITY=1")
        assertThat(result.review.engineOutcome).isEqualTo("DECLINE")
        assertThat(emitted.map { it.eventType }).containsExactly("credit.decline_review.requested")
        val payload = ObjectMapper().readTree(emitted.single().payload)
        assertThat(payload["schemaVersion"].asInt()).isEqualTo(1)
        assertThat(
            payload["engineReasonCodes"].values().map {
                it.asText()
            },
        ).containsExactly("AFFORDABILITY_FAILED:starter-aff-dsti")
    }

    @Test
    fun `a decline already made or confirmed by a human is refused - the loop guard`() {
        val app = declined(decidedBy = "officer-1").also(::stubApp)

        assertThat(refusalCode { request(app) }).isEqualTo(DeclineReviewRefusedException.NOT_ENGINE_DECLINE)
        verify(exactly = 0) { reviews.insert(any()) }
        assertThat(emitted).isEmpty()
    }

    @Test
    fun `an application that is not DECLINED, or was not declined by the engine, is refused`() {
        val referred = declined(status = OriginationState.FOUR_EYES, outcome = "REFER").also(::stubApp)
        assertThat(refusalCode { request(referred) }).isEqualTo(DeclineReviewRefusedException.NOT_ENGINE_DECLINE)

        val noEngineEvidence = declined(outcome = null, engineAt = null).also(::stubApp)
        assertThat(
            refusalCode {
                request(noEngineEvidence)
            },
        ).isEqualTo(DeclineReviewRefusedException.NOT_ENGINE_DECLINE)
    }

    @Test
    fun `the window is bounded - one day inside is accepted, one second past is refused`() {
        val inside = declined(
            engineAt = OffsetDateTime.ofInstant(now.minusSeconds(WINDOW_DAYS * DAY - 1), ZoneOffset.UTC),
        ).also(::stubApp)
        assertThat(request(inside).created).isTrue()

        val past = declined(
            engineAt = OffsetDateTime.ofInstant(now.minusSeconds(WINDOW_DAYS * DAY + 1), ZoneOffset.UTC),
        ).also(::stubApp)
        assertThat(refusalCode { request(past) }).isEqualTo(DeclineReviewRefusedException.WINDOW_ELAPSED)
    }

    @Test
    fun `only the applicant may request - a foreign party reads as not found`() {
        val app = declined().also(::stubApp)

        assertThat(
            refusalCode {
                request(app, owner = UUID.randomUUID())
            },
        ).isEqualTo(DeclineReviewRefusedException.NOT_FOUND)
        verify(exactly = 0) { reviews.insert(any()) }
    }

    @Test
    fun `a repeat request returns the existing review and writes nothing`() {
        val app = declined().also(::stubApp)
        val existing = DeclineReview(
            UUID.randomUUID(),
            app.id.value,
            party,
            OffsetDateTime.ofInstant(now, ZoneOffset.UTC),
            "DECLINE",
            null,
            null,
            OffsetDateTime.ofInstant(now, ZoneOffset.UTC),
        )
        every { reviews.loadByApplication(app.id.value) } returns Uni.createFrom().item(existing)

        val result = request(app)

        assertThat(result.created).isFalse()
        assertThat(result.review).isEqualTo(existing)
        verify(exactly = 0) { reviews.insert(any()) }
        assertThat(emitted).isEmpty()
    }

    // --- decision -------------------------------------------------------------------------------------

    private fun pendingReview(app: LoanApplication) = DeclineReview(
        UUID.randomUUID(),
        app.id.value,
        app.partyId,
        OffsetDateTime.ofInstant(now, ZoneOffset.UTC),
        "DECLINE",
        app.decisionReasons,
        app.policyVersions,
        app.decidedEngineAt!!,
    ).also { every { reviews.loadById(it.id) } returns Uni.createFrom().item(it) }

    private fun claims(rows: Int = 1) = every {
        reviews.claimDecision(any(), any(), any(), any(), any(), any())
    } returns Uni.createFrom().item(rows)

    private fun decide(review: DeclineReview, outcome: DeclineReviewDecision, reviewer: String = "reviewer-1") =
        service.decide(
            review.id,
            DeclineReviewDecisionRequest(outcome, "income documents were not in the file"),
            reviewer,
        )
            .await().indefinitely()

    @Test
    fun `confirm records the human decision, creates no successor and emits one confirmed event`() {
        val app = declined().also(::stubApp)
        val review = pendingReview(app)
        claims()

        val decided = decide(review, DeclineReviewDecision.CONFIRMED)

        assertThat(decided.status).isEqualTo(DeclineReviewStatus.CONFIRMED)
        assertThat(decided.successorApplicationId).isNull()
        assertThat(saved).isEmpty()
        assertThat(emitted.map { it.eventType }).containsExactly("credit.decline_review.confirmed")
    }

    @Test
    fun `overturn opens a linked successor in FOUR_EYES proposed by the reviewer, without the engine evidence`() {
        val app = declined().also(::stubApp)
        val review = pendingReview(app)
        claims()

        val decided = decide(review, DeclineReviewDecision.OVERTURNED, reviewer = "reviewer-7")

        val successor = saved.single()
        assertThat(decided.successorApplicationId).isEqualTo(successor.id.value)
        assertThat(successor.id).isNotEqualTo(app.id)
        assertThat(successor.status).isEqualTo(OriginationState.FOUR_EYES)
        assertThat(successor.proposedBy).isEqualTo("reviewer-7")
        assertThat(successor.decidedBy).isNull()
        assertThat(successor.predecessorApplicationId).isEqualTo(app.id.value)
        assertThat(successor.partyId).isEqualTo(app.partyId)
        assertThat(successor.decisionOutcome).isNull()
        assertThat(successor.decisionInputHash).isNull()
        assertThat(emitted.map { it.eventType })
            .containsExactly("credit.decline_review.overturned", "credit.application.transition")
        // The timer is reported for the successor's FOUR_EYES entry even when the backend answers NOT_ARMED.
        verify(exactly = 1) { workflow.stateEntered(successor.id, OriginationState.FOUR_EYES, null) }
    }

    @Test
    fun `an overturn whose original first due date has passed gives the successor a future one by the intake rule`() {
        val app = declined(firstDue = LocalDate.parse("2026-10-01")).also(::stubApp)
        val review = pendingReview(app)
        claims()

        decide(review, DeclineReviewDecision.OVERTURNED)

        val successor = saved.single()
        // now = 2026-11-12: first of the month after next.
        assertThat(successor.firstDueDate).isEqualTo(LocalDate.parse("2027-01-01"))
        assertThat(successor.firstDueDate).isAfter(LocalDate.ofInstant(now, ZoneOffset.UTC))
    }

    private fun floating() = LoanRateTerms(
        rateType = LoanRateType.FLOATING,
        rateIndex = LoanRateIndex.PRIBOR_3M,
        spread = BigDecimal("0.02"),
        resetFrequencyMonths = 3,
        nextResetDate = LocalDate.parse("2027-04-01"),
    )

    private fun assertRefusedBeforeAnyWrite(review: DeclineReview) {
        assertThat(
            refusalCode { decide(review, DeclineReviewDecision.OVERTURNED) },
        ).isEqualTo(DeclineReviewRefusedException.SUCCESSOR_NOT_ORIGINABLE)
        // The review stays REQUESTED: no claim, no successor, no event, no timer.
        verify(exactly = 0) { reviews.claimDecision(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { workflow.stateEntered(any(), any(), any()) }
        assertThat(saved).isEmpty()
        assertThat(emitted).isEmpty()
    }

    @Test
    fun `an overturn to a FLOATING rate while floating origination is off is refused and the review stays open`() {
        val app = declined(rateTerms = floating()).also(::stubApp)
        val review = pendingReview(app)
        claims()

        assertRefusedBeforeAnyWrite(review)
    }

    @Test
    fun `with floating origination on, a FLOATING successor is opened`() {
        service = service(enforcePack = false, floatingEnabled = true)
        val app = declined(rateTerms = floating()).also(::stubApp)
        val review = pendingReview(app)
        claims()

        decide(review, DeclineReviewDecision.OVERTURNED)

        assertThat(saved.single().rateTerms.rateType).isEqualTo(LoanRateType.FLOATING)
    }

    @Test
    fun `an overturn for a product origination is not allowed for is refused and the review stays open`() {
        // Pack enforcement on and no active pack: intake would refuse this application today.
        service = service(enforcePack = true)
        val app = declined().also(::stubApp)
        val review = pendingReview(app)
        claims()

        assertRefusedBeforeAnyWrite(review)
    }

    @Test
    fun `confirming is not gated on originability - nothing is opened`() {
        service = service(enforcePack = true)
        val app = declined(rateTerms = floating()).also(::stubApp)
        val review = pendingReview(app)
        claims()

        assertThat(decide(review, DeclineReviewDecision.CONFIRMED).status).isEqualTo(DeclineReviewStatus.CONFIRMED)
    }

    @Test
    fun `the reviewer's free text never reaches an event`() {
        val app = declined().also(::stubApp)
        val review = pendingReview(app)
        claims()

        decide(review, DeclineReviewDecision.OVERTURNED)

        assertThat(emitted).allSatisfy { assertThat(it.payload).doesNotContain("income documents") }
    }

    /**
     * What this guard really enforces: a principal NAMED as the party id. Real staff principals are not
     * party ids and no staff-to-party mapping exists, so this is not a conflict-of-interest check.
     */
    @Test
    fun `a reviewer whose principal name is the applicant's party id is refused`() {
        val app = declined().also(::stubApp)
        val review = pendingReview(app)

        assertThat(refusalCode { decide(review, DeclineReviewDecision.OVERTURNED, reviewer = party.toString()) })
            .isEqualTo(DeclineReviewRefusedException.SELF_REVIEW)
        assertThat(saved).isEmpty()
    }

    @Test
    fun `a review decided in the meantime loses the claim and writes no event`() {
        val app = declined().also(::stubApp)
        val review = pendingReview(app)
        claims(rows = 0)

        assertThat(refusalCode { decide(review, DeclineReviewDecision.OVERTURNED) })
            .isEqualTo(DeclineReviewRefusedException.ALREADY_DECIDED)
        // The claim was attempted and lost (the 0-row branch), and nothing after it ran: no event and
        // no four-eyes timer for a successor that is not going to exist.
        verify(exactly = 1) { reviews.claimDecision(review.id, any(), any(), any(), any(), any()) }
        assertThat(emitted).isEmpty()
        verify(exactly = 0) { workflow.stateEntered(any(), any(), any()) }
        // The successor IS saved before the claim — the review row's successor_application_id is a
        // foreign key — so it is the failed transaction that removes it again. That rollback is NOT
        // exercised here (mocks) nor in the IT.
        assertThat(saved).hasSize(1)
    }

    @Test
    fun `an already decided or unknown review is refused`() {
        val app = declined().also(::stubApp)
        val decidedReview = pendingReview(app).copy(status = DeclineReviewStatus.CONFIRMED).also {
            every { reviews.loadById(it.id) } returns Uni.createFrom().item(it)
        }
        assertThat(refusalCode { decide(decidedReview, DeclineReviewDecision.OVERTURNED) })
            .isEqualTo(DeclineReviewRefusedException.ALREADY_DECIDED)

        val unknown = pendingReview(app).also { every { reviews.loadById(it.id) } returns Uni.createFrom().nullItem() }
        assertThat(refusalCode { decide(unknown, DeclineReviewDecision.CONFIRMED) })
            .isEqualTo(DeclineReviewRefusedException.NOT_FOUND)
    }

    @Test
    fun `a decision needs a real reason and a decided outcome - impossible to overturn without a recorded reason`() {
        assertThatThrownBy { DeclineReviewDecisionRequest(DeclineReviewDecision.OVERTURNED, "   short ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { DeclineReviewDecisionRequest(DeclineReviewDecision.OVERTURNED, "") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private companion object {
        const val WINDOW_DAYS = 30L
        const val DAY = 86_400L
        const val HASH_LENGTH = 64
    }
}
