// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.BorrowerAccountLookupPort
import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.CatalogLoanProfile
import com.openbank.lending.application.port.out.CatalogLoanProfilePort
import com.openbank.lending.application.port.out.CollateralRepository
import com.openbank.lending.application.port.out.CollateralValuationPort
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.application.port.out.RiskParameterSource
import com.openbank.lending.application.port.out.StarterCreditPolicy
import com.openbank.lending.domain.model.CatalogLoanSnapshot
import com.openbank.lending.domain.model.Collateral
import com.openbank.lending.domain.model.CollateralDecisionRequest
import com.openbank.lending.domain.model.CollateralRequest
import com.openbank.lending.domain.model.CollateralStatus
import com.openbank.lending.domain.model.CollateralType
import com.openbank.lending.domain.model.DecisionRequest
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanApplicationRequest
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanProvisioningRecord
import com.openbank.lending.domain.model.LoanRateIndex
import com.openbank.lending.domain.model.LoanRateTerms
import com.openbank.lending.domain.model.LoanRateType
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.RescheduleRequest
import com.openbank.lending.domain.model.WriteOffRequest
import com.openbank.lending.infrastructure.adapter.NoOpOriginationWorkflowPort
import com.openbank.lending.infrastructure.client.BorrowerCreditClient
import com.openbank.lending.infrastructure.client.TransactionAck
import com.openbank.lending.infrastructure.client.TransactionServiceRestClient
import com.openbank.lending.infrastructure.compliance.CompliancePackGuard
import com.openbank.lending.infrastructure.compliance.OriginationConfig
import com.openbank.libs.domain.identifiers.CollateralId
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.EclInputs
import com.openbank.libs.lending.Ifrs9Stage
import com.openbank.libs.lending.compliance.CompliancePackRegistry
import com.openbank.libs.lending.origination.OriginationState
import com.openbank.libs.market.OfferingMarkets
import io.mockk.CapturingSlot
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class LendingServiceTest {

    private val applications = mockk<LoanApplicationRepository>()
    private val loans = mockk<LoanRepository>()
    private val installments = mockk<InstallmentRepository>()
    private val collateral = mockk<CollateralRepository>()
    private val ledger = mockk<LedgerPostingPort>()
    private val valuation = mockk<CollateralValuationPort>()
    private val riskParameters = mockk<RiskParameterSource>()
    private val events = mockk<LoanEventEmitter>()

    private val preparedAccruals = mutableMapOf<String, LedgerPosting>()
    private val intents = mutableMapOf<UUID, com.openbank.lending.application.port.out.AccrualIntent>()
    private val intentSources = mutableMapOf<UUID, LoanInstallment>()
    private var accrualRuns: com.openbank.lending.infrastructure.servicing.RecordingCloseJobRuns? = null

    @org.junit.jupiter.api.BeforeEach
    fun stubEventEmitter() {
        every { ledger.prepareAccrual(any()) } answers {
            val p = firstArg<LedgerPosting>()
            preparedAccruals[p.reference] = p
            com.openbank.lending.application.port.out.PreparedAccrualPosting(
                p.reference,
                UUID.nameUUIDFromBytes(p.reference.toByteArray(Charsets.UTF_8)),
                p.accountingDate!!,
                p.reference,
            )
        }
        every { ledger.postPreparedAccrual(any()) } answers {
            val p = firstArg<com.openbank.lending.application.port.out.PreparedAccrualPosting>()
            ledger.post(preparedAccruals.getValue(p.reference)).map {
                com.openbank.lending.application.port.out.AccrualPostingReceipt(
                    UUID.nameUUIDFromBytes((p.reference + ":journal").toByteArray()),
                    p.transactionId,
                    p.accountingDate,
                )
            }
        }
        service.forbearance = object : com.openbank.lending.application.port.out.ForbearanceMeasureRepository {
            override fun record(measure: com.openbank.lending.domain.model.ForbearanceMeasure): Uni<Unit> {
                measures += measure
                return Uni.createFrom().item(Unit)
            }
        }
        service.accrualProgress = object : com.openbank.lending.application.port.out.AccrualProgressPort {
            override fun begin(
                i: LoanInstallment,
                day: LocalDate,
                prepare: () -> com.openbank.lending.application.port.out.PreparedAccrualPosting?,
            ): Uni<com.openbank.lending.application.port.out.AccrualIntent> {
                intentSources[i.id] = i
                return Uni.createFrom().item(
                    intents.getOrPut(i.id) {
                        com.openbank.lending.application.port.out.AccrualIntent(i.id, day, prepare(), false)
                    },
                )
            }
            override fun complete(
                i: com.openbank.lending.application.port.out.AccrualIntent,
                receipt: com.openbank.lending.application.port.out.AccrualPostingReceipt?,
                at: OffsetDateTime,
            ): Uni<Unit> {
                if (intents.getValue(i.installmentId).completed) return Uni.createFrom().item(Unit)
                val source = intentSources.getValue(i.installmentId)
                return installments.markAccrued(i.installmentId, at).flatMap {
                    if (receipt == null) {
                        Uni.createFrom().item(Unit)
                    } else {
                        events.emit(
                            LendingOutboxMessage(
                                aggregateId = source.loanId.value,
                                eventType = "loan.interest_accrued",
                                payload = """{"aggregateType":"LOAN","aggregateId":"${source.loanId.value}",""" +
                                    """"loanId":"${source.loanId.value}","installment":${source.number},""" +
                                    """"interest":"${source.interest}","dueDate":"${source.dueDate}",""" +
                                    """"occurredAt":"${at.toInstant()}","sourceService":"lending"}""",
                            ),
                        )
                    }
                }.invoke { _ ->
                    intents[i.installmentId] = i.copy(completed = true)
                    accrualRuns?.let { runs ->
                        val key =
                            i.businessDate to com.openbank.lending.infrastructure.servicing.LendingCloseJobs.ACCRUAL
                        runs.pendingItems[key] = (runs.pendingItems[key] ?: 0) + 1
                        if (receipt != null) runs.addJournals(receipt.accountingDate, key.second, 1)
                    }
                }
            }
        }

        every { loans.withLocked<Any>(any(), any()) } answers {
            loans.findById(firstArg()).flatMap(secondArg<(Loan?) -> Uni<Any>>())
        }
        every { applications.withLocked<Any>(any(), any()) } answers {
            applications.findById(firstArg()).flatMap(secondArg<(LoanApplication?) -> Uni<Any>>())
        }
        every { provisioning.findLatestByLoan(any()) } returns Uni.createFrom().nullItem()

        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }
    }
    private class MutableAccrualClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): java.time.ZoneId = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = Clock.fixed(now, zone)
    }

    private val clock = MutableAccrualClock(Instant.parse("2024-01-01T00:00:00Z"))
    private val provisioning = mockk<ProvisioningRepository>()
    private val borrowerAccounts = mockk<BorrowerAccountLookupPort>()
    private val borrowerCredit = mockk<BorrowerCreditPort>()
    private val catalogLoanProfiles = mockk<CatalogLoanProfilePort>()

    private val service = LendingService(
        applications,
        loans,
        installments,
        collateral,
        ledger,
        valuation,
        riskParameters,
        events,
        clock,
        provisioning,
        CompliancePackGuard(CompliancePackRegistry(), clock, enforced = false),
        OriginationConfig(false, false),
        NoOpOriginationWorkflowPort(),
        OriginationDecisionService(
            mockk<com.openbank.lending.application.port.out.CreditBureauPort> {
                every { assess(any(), any()) } returns Uni.createFrom().item(
                    com.openbank.lending.application.port.out.CreditAssessment(null, false, "test-bureau", true),
                )
            },
            StarterCreditPolicy(),
            CompliancePackGuard(CompliancePackRegistry(), clock, enforced = false),
            clock,
        ),
        borrowerAccounts,
        borrowerCredit,
        catalogLoanProfiles,
    )

    private val partyId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val firstDue = LocalDate.parse("2026-06-30")

    private fun eur(v: String) = Money.of(v, "EUR")

    /**
     * The conditional UPDATE that claims an origination transition (issue #3850). [claimed] is the
     * row count the database returns: `1` won the row, `0` lost the race to another caller.
     */
    private fun stubClaim(claimed: Int = 1) {
        every { applications.compareAndSetStatus(any(), any(), any(), any(), any(), any()) } returns
            Uni.createFrom().item(claimed)
        // The ASSESSMENT leg claims through the decision-carrying overload instead, so both must be
        // stubbed for a walk that crosses that state.
        every { applications.compareAndSetDecision(any(), any()) } returns Uni.createFrom().item(claimed)
    }

    private fun verifyClaims(times: Int) =
        verify(exactly = times) { applications.compareAndSetStatus(any(), any(), any(), any(), any(), any()) }

    @Test
    fun `advance walks the canonical path skipping optional states by default`() {
        val app = proposedApplication().copy(status = OriginationState.SUBMITTED)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        val result = service.advance(app.id, "officer-1").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.KYC_PENDING)
        verifyClaims(1)
    }

    /**
     * The half `OriginationConcurrentAdvanceIT` can only observe indirectly (issue #3850). The
     * service computes the transition BEFORE it writes, so when the conditional UPDATE claims no
     * row it is already holding a fully-advanced application — it must refuse, and it must not emit
     * the evidence or signal the workflow for a step it did not take. `events.emit` is stubbed here,
     * so a regression that emitted anyway would be caught by the verify rather than by an error.
     */
    @Test
    fun `losing the advance race refuses and emits no transition evidence`() {
        val app = proposedApplication().copy(status = OriginationState.SUBMITTED)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim(claimed = 0)

        assertThatThrownBy { service.advance(app.id, "officer-1").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("no longer in SUBMITTED")

        verify(exactly = 0) { events.emit(any<LendingOutboxMessage>()) }
    }

    @Test
    fun `advance from ASSESSMENT reaches DECISION_PENDING and cannot skip four-eyes`() {
        val app = proposedApplication().copy(status = OriginationState.ASSESSMENT)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        val first = service.advance(app.id, "officer-1").await().indefinitely()
        assertThat(first.status).isEqualTo(OriginationState.DECISION_PENDING)

        every { applications.findById(app.id) } returns Uni.createFrom().item(first)
        val second = service.advance(app.id, "officer-1").await().indefinitely()
        assertThat(second.status).isEqualTo(OriginationState.FOUR_EYES)
    }

    @Test
    fun `advance refuses the four-eyes state for the proposer and leaves it unchanged`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        assertThatThrownBy { service.advance(app.id, "alice").await().indefinitely() }
            .isInstanceOf(OriginationRefusedException::class.java)
            .hasMessageContaining("/decision")
            .satisfies({
                assertThat((it as OriginationRefusedException).code).isEqualTo("FOUR_EYES_DECISION_REQUIRED")
            })

        verifyClaims(0)
        assertRefusalRecorded("ADVANCE", "FOUR_EYES_DECISION_REQUIRED", "alice")
    }

    /** The refusal reached the durable evidence channel, as its own event type, and no transition did. */
    private fun assertRefusalRecorded(action: String, code: String, actor: String) {
        val sent = mutableListOf<LendingOutboxMessage>()
        verify(atLeast = 1) { events.emit(capture(sent)) }
        assertThat(sent.map { it.eventType }).containsOnly("credit.application.transition.refused")
        val payload = sent.single().payload
        assertThat(payload).contains("\"attemptedAction\":\"$action\"", "\"code\":\"$code\"", "\"outcome\":\"REFUSED\"")
        assertThat(payload).contains("\"actorId\":\"$actor\"")
    }

    @Test
    fun `advance past the decision point without a recorded decider is refused and recorded`() {
        listOf(
            OriginationState.OFFERED,
            OriginationState.AWAITING_SIGNATURE,
            OriginationState.SIGNED,
            OriginationState.REFLECTION_PERIOD,
        ).forEach { state ->
            clearMocks(events, answers = false)
            val app = proposedApplication(proposer = "alice").copy(status = state, decidedBy = null)
            every { applications.findById(app.id) } returns Uni.createFrom().item(app)
            stubClaim()

            assertThatThrownBy { service.advance(app.id, "alice").await().indefinitely() }
                .describedAs("%s", state)
                .isInstanceOf(OriginationRefusedException::class.java)
                .satisfies({
                    assertThat((it as OriginationRefusedException).code).isEqualTo("FOUR_EYES_DECISION_MISSING")
                })
            assertRefusalRecorded("ADVANCE", "FOUR_EYES_DECISION_MISSING", "alice")
        }
        verifyClaims(0)
    }

    @Test
    fun `advance past the decision point with a recorded decider is unaffected`() {
        val app = proposedApplication(proposer = "alice").copy(status = OriginationState.OFFERED, decidedBy = "bob")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        assertThat(service.advance(app.id, "alice").await().indefinitely().status)
            .isEqualTo(OriginationState.AWAITING_SIGNATURE)
    }

    @Test
    fun `disburse refuses a ready application with no recorded decision, and records it`() {
        val app = proposedApplication(
            proposer = "alice",
        ).copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = null)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.disburse(app.id, "dave").await().indefinitely() }
            .isInstanceOf(OriginationRefusedException::class.java)
            .satisfies({ assertThat((it as OriginationRefusedException).code).isEqualTo("FOUR_EYES_DECISION_MISSING") })

        verify(exactly = 0) { loans.save(any()) }
        assertRefusalRecorded("DISBURSE", "FOUR_EYES_DECISION_MISSING", "dave")
    }

    @Test
    fun `disburse refuses the proposer as disburser, and records it`() {
        val app = proposedApplication(
            proposer = "alice",
        ).copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.disburse(app.id, "alice").await().indefinitely() }
            .isInstanceOf(OriginationRefusedException::class.java)
            .satisfies({ assertThat((it as OriginationRefusedException).code).isEqualTo("SEGREGATION_OF_DUTIES") })

        verify(exactly = 0) { loans.save(any()) }
        assertRefusalRecorded("DISBURSE", "SEGREGATION_OF_DUTIES", "alice")
    }

    @Test
    fun `refusal evidence is valid JSON for any principal name and round-trips it exactly`() {
        val hostile = "ev\\il\"actor\u0001\n"
        val app = proposedApplication(proposer = hostile)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.advance(app.id, hostile).await().indefinitely() }
            .isInstanceOf(OriginationRefusedException::class.java)

        val sent = mutableListOf<LendingOutboxMessage>()
        verify(atLeast = 1) { events.emit(capture(sent)) }
        val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(sent.single().payload)
        assertThat(tree.get("actorId").asText()).isEqualTo(hostile)
        assertThat(tree.get("code").asText()).isEqualTo("FOUR_EYES_DECISION_REQUIRED")
        assertThat(tree.get("aggregateId").asText()).isEqualTo(app.id.value.toString())
        assertThat(tree.get("aggregateType").asText()).isEqualTo("LOAN_APPLICATION")
    }

    @Test
    fun `a refused self-decision is recorded as refusal evidence`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.decide(app.id, DecisionRequest(approve = true), "alice").await().indefinitely() }
            .isInstanceOf(OriginationRefusedException::class.java)

        assertRefusalRecorded("DECIDE", "SEGREGATION_OF_DUTIES", "alice")
    }

    @Test
    fun `advance refuses the four-eyes state for anyone, not only the proposer`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        assertThatThrownBy { service.advance(app.id, "bob").await().indefinitely() }
            .isInstanceOf(OriginationRefusedException::class.java)
            .satisfies({
                assertThat((it as OriginationRefusedException).code).isEqualTo("FOUR_EYES_DECISION_REQUIRED")
            })

        verifyClaims(0)
    }

    @Test
    fun `advanceIfInState cannot carry a timer past the four-eyes state either`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        assertThatThrownBy {
            service.advanceIfInState(app.id, OriginationState.FOUR_EYES.name, "timer").await().indefinitely()
        }.isInstanceOf(OriginationRefusedException::class.java)

        verifyClaims(0)
    }

    @Test
    fun `decide records the decider so disbursement segregation has an approver to compare`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        val declined = service.decide(app.id, DecisionRequest(approve = false), "bob").await().indefinitely()

        assertThat(declined.status).isEqualTo(OriginationState.DECLINED)
        assertThat(declined.decidedBy).isEqualTo("bob")
    }

    @Test
    fun `advance refuses a terminal state`() {
        val app = proposedApplication().copy(status = OriginationState.DISBURSED)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.advance(app.id, "officer-1").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `advance emits the canonical transition evidence into the outbox (ADR-0214)`() {
        val app = proposedApplication().copy(status = OriginationState.SUBMITTED, packVersion = 1)
        val evidenceSlot: CapturingSlot<LendingOutboxMessage> = slot()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()
        every { events.emit(capture(evidenceSlot)) } returns Uni.createFrom().item(Unit)

        service.advance(app.id, "officer-1").await().indefinitely()

        assertThat(evidenceSlot.captured.eventType).isEqualTo("credit.application.transition")
        assertThat(evidenceSlot.captured.payload).contains("\"fromState\":\"SUBMITTED\"")
            .contains("\"toState\":\"KYC_PENDING\"")
            .contains("\"actorId\":\"officer-1\"")
            .contains("\"packVersion\":1")
            .contains("\"correlationId\":\"${app.id.value}\"")
            .contains("\"sourceService\":\"lending\"")
    }

    @Test
    fun `decide emits four-eyes evidence with the checker identity`() {
        val app = proposedApplication(proposer = "alice")
        val evidenceSlot: CapturingSlot<LendingOutboxMessage> = slot()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()
        every { events.emit(capture(evidenceSlot)) } returns Uni.createFrom().item(Unit)

        service.decide(app.id, DecisionRequest(approve = true, reason = "solid affordability"), "bob")
            .await().indefinitely()

        assertThat(evidenceSlot.captured.payload).contains("\"toState\":\"OFFERED\"")
            .contains("\"actorId\":\"bob\"")
            .contains("solid affordability")
    }

    @Test
    fun `advance from ASSESSMENT runs the deterministic engine and records an APPROVE with band`() {
        val app = proposedApplication().copy(
            status = OriginationState.ASSESSMENT,
            verifiedIncomeMonthly = eur("50000.00"),
            existingDebtServiceMonthly = eur("0"),
            existingDebtOutstanding = eur("0"),
            ageYears = 35,
            residency = "CZ",
            jurisdiction = "CZ",
            productType = "CONSUMER_CREDIT",
            packVersion = 1,
        )
        val evidenceSlot = mutableListOf<LendingOutboxMessage>()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()
        every { events.emit(capture(evidenceSlot)) } returns Uni.createFrom().item(Unit)

        val result = service.advance(app.id, "officer-1").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.DECISION_PENDING)
        assertThat(result.decisionOutcome).isEqualTo("APPROVE")
        assertThat(result.decisionPriceBand).isEqualTo("PRIME")
        assertThat(result.decisionInputHash).hasSize(64)
        assertThat(evidenceSlot.map { it.eventType }).contains("credit.decision.evaluated")

        // The claim must carry the evidence into the database, not just into the response. Until
        // `compareAndSetDecision` existed the ASSESSMENT leg claimed through `compareAndSetStatus`,
        // which writes neither outcome nor price band, so every engine column stayed NULL while
        // these very assertions passed against the in-memory copy.
        val claimed = slot<LoanApplication>()
        verify(exactly = 1) { applications.compareAndSetDecision(capture(claimed), OriginationState.ASSESSMENT) }
        assertThat(claimed.captured.decisionOutcome).isEqualTo("APPROVE")
        assertThat(claimed.captured.decisionPriceBand).isEqualTo("PRIME")
        assertThat(claimed.captured.decisionInputHash).isEqualTo(result.decisionInputHash)
        assertThat(claimed.captured.decidedEngineAt).isNotNull()
        verify(exactly = 0) { applications.compareAndSetStatus(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `advance from ASSESSMENT declines an unaffordable application (fail-closed floor)`() {
        val app = proposedApplication().copy(
            status = OriginationState.ASSESSMENT,
            verifiedIncomeMonthly = eur("2000.00"),
            existingDebtServiceMonthly = eur("0"),
            existingDebtOutstanding = eur("0"),
            ageYears = 35,
            residency = "CZ",
        )
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        val result = service.advance(app.id, "officer-1").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.DECLINED)
        assertThat(result.decisionOutcome).isEqualTo("DECLINE")
        assertThat(result.decisionReasons).contains("AFFORDABILITY_FAILED")
    }

    @Test
    fun `advance from ASSESSMENT with a missing input refers, never silently approves`() {
        val app = proposedApplication().copy(status = OriginationState.ASSESSMENT)
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        val result = service.advance(app.id, "officer-1").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.DECISION_PENDING)
        assertThat(result.decisionOutcome).isEqualTo("REFER")
        assertThat(result.decisionReasons).contains("INPUT_MISSING")
    }

    @Test
    fun `sandbox straight-through drives a fresh application to READY_TO_DISBURSE`() {
        val stp = LendingService(
            applications, loans, installments, collateral, ledger,
            valuation, riskParameters, events, clock, provisioning,
            CompliancePackGuard(CompliancePackRegistry(), clock, enforced = false),
            OriginationConfig(true, false),
            NoOpOriginationWorkflowPort(),
            OriginationDecisionService(
                mockk<com.openbank.lending.application.port.out.CreditBureauPort> {
                    every { assess(any(), any()) } returns Uni.createFrom().item(
                        com.openbank.lending.application.port.out.CreditAssessment(null, false, "test-bureau", true),
                    )
                },
                StarterCreditPolicy(),
                CompliancePackGuard(CompliancePackRegistry(), clock, enforced = false),
                clock,
            ),
            borrowerAccounts,
            borrowerCredit,
        )
        val slot: CapturingSlot<LoanApplication> = slot()
        every { applications.save(capture(slot)) } answers { Uni.createFrom().item(slot.captured) }

        val result = stp.apply(sampleRequest(), "alice").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.READY_TO_DISBURSE)
        assertThat(result.decidedBy).isEqualTo(OriginationConfig.SANDBOX_ACTOR)
    }

    private fun sampleRequest() = LoanApplicationRequest(
        partyId = partyId,
        requestedAmount = eur("12000.00"),
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 12,
        firstDueDate = firstDue,
    )

    private val fixedNow = OffsetDateTime.ofInstant(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC)

    private fun proposedApplication(proposer: String = "alice") = LoanApplication(
        partyId = partyId,
        requestedAmount = eur("12000.00"),
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 12,
        firstDueDate = firstDue,
        proposedBy = proposer,
        status = OriginationState.FOUR_EYES,
        createdAt = fixedNow,
    )

    @Test
    fun `apply saves a SUBMITTED application`() {
        val slot: CapturingSlot<LoanApplication> = slot()
        every { applications.save(capture(slot)) } answers { Uni.createFrom().item(slot.captured) }

        val result = service.apply(sampleRequest(), "alice").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.SUBMITTED)
        assertThat(result.proposedBy).isEqualTo("alice")
        assertThat(result.decidedBy).isNull()
        verify(exactly = 1) { applications.save(any()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `catalog offering overrides client price and persists immutable snapshot`(scoped: Boolean) {
        val slot: CapturingSlot<LoanApplication> = slot()
        val offeringId = UUID.fromString("10000000-0000-0000-0000-000000000012")
        val snapshot = CatalogLoanSnapshot(
            offeringId,
            UUID.fromString("20000000-0000-0000-0000-000000000012"),
            "b".repeat(64),
            2,
        )
        every { catalogLoanProfiles.resolvePublished(offeringId) } returns Uni.createFrom().item(
            CatalogLoanProfile(
                snapshot = snapshot,
                currency = "EUR",
                tenorMonths = 12,
                method = AmortizationMethod.ANNUITY,
                nominalAnnualRate = BigDecimal("0.0699"),
                minPrincipal = null,
                maxPrincipal = null,
                markets = if (scoped) OfferingMarkets(setOf("CZ", "SK")) else null,
            ),
        )
        every { applications.save(capture(slot)) } answers { Uni.createFrom().item(slot.captured) }

        val result = service.apply(sampleRequest().copy(catalogOfferingId = offeringId), "alice").await().indefinitely()

        assertThat(result.nominalAnnualRate).isEqualByComparingTo("0.0699")
        assertThat(result.catalogSnapshot).isEqualTo(snapshot)
        assertThat(result.jurisdiction).isEqualTo(if (scoped) "CZ" else null)
        verify(exactly = 1) { catalogLoanProfiles.resolvePublished(offeringId) }
    }

    @ParameterizedTest
    @CsvSource(
        "SK, CZ, outside the Czech domestic route",
        "CZ, SK, requires the Czech domestic jurisdiction",
    )
    fun `domestic application rejects foreign catalogue scope or jurisdiction`(
        market: String,
        jurisdiction: String,
        reason: String,
    ) {
        val offeringId = UUID.fromString("10000000-0000-0000-0000-000000000012")
        val revisionId = UUID.fromString("20000000-0000-0000-0000-000000000012")
        val profile = CatalogLoanProfile(
            snapshot = CatalogLoanSnapshot(offeringId, revisionId, "b".repeat(64), 2),
            currency = "EUR",
            tenorMonths = 12,
            method = AmortizationMethod.ANNUITY,
            nominalAnnualRate = BigDecimal("0.0699"),
            minPrincipal = null,
            maxPrincipal = null,
            markets = OfferingMarkets(setOf(market)),
        )
        every { catalogLoanProfiles.resolvePublished(offeringId) } returns Uni.createFrom().item(profile)

        assertThatThrownBy {
            val request = sampleRequest().copy(catalogOfferingId = offeringId, jurisdiction = jurisdiction)
            service.apply(request, "alice").await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining(reason)

        verify(exactly = 0) { applications.save(any()) }
    }

    @Test
    fun `decide rejects a four-eyes violation when approver equals proposer`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy {
            service.decide(app.id, DecisionRequest(approve = true), "alice").await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Four-eyes")

        verifyClaims(0)
    }

    @Test
    fun `decide approves when a different officer signs off`() {
        val app = proposedApplication(proposer = "alice")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        stubClaim()

        val result = service.decide(app.id, DecisionRequest(approve = true), "bob").await().indefinitely()

        assertThat(result.status).isEqualTo(OriginationState.OFFERED)
        assertThat(result.decidedBy).isEqualTo("bob")
        verifyClaims(1)
    }

    private val borrowerAccountId = UUID.fromString("22222222-2222-2222-2222-222222222222")

    /** The disbursement's happy-path customer-credit leg: an EUR CURRENT account is found and paid. */
    private fun stubBorrowerCreditSucceeds() {
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns
            Uni.createFrom().item(borrowerAccountId)
        every { borrowerCredit.credit(any(), any(), any()) } returns Uni.createFrom().item(Unit)
    }

    @Test
    fun `disburse books the loan, persists a 12-row schedule and posts the disbursement`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        val rowsSlot: CapturingSlot<List<LoanInstallment>> = slot()
        val postingSlot: CapturingSlot<LedgerPosting> = slot()

        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(capture(rowsSlot)) } answers { Uni.createFrom().item(rowsSlot.captured) }
        stubClaim()
        every { ledger.post(capture(postingSlot)) } returns Uni.createFrom().item(Unit)
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }
        stubBorrowerCreditSucceeds()

        val loan = service.disburse(app.id, "dave").await().indefinitely()

        assertThat(loan.principal).isEqualTo(eur("12000.00"))
        assertThat(loan.method).isEqualTo(AmortizationMethod.ANNUITY)
        // The whole contractual schedule is persisted and closes to zero.
        assertThat(rowsSlot.captured).hasSize(12)
        assertThat(rowsSlot.captured.last().closingBalance).isEqualTo(eur("0.00"))
        // Cash leaves the bank exactly once, for the full principal — booked to the loan's own
        // internal GL accounts.
        assertThat(postingSlot.captured.amount).isEqualTo(eur("12000.00"))
        verify(exactly = 1) { ledger.post(any()) }
        // ...and separately, the borrower is actually paid: this is the fix for #3931, where the
        // ledger journal above used to be the ONLY booking a disbursement made — an asset for the
        // bank, and nothing for the customer, who ended up owing a loan they never received.
        verify(exactly = 1) { borrowerAccounts.findCurrentAccount(partyId, "EUR") }
        verify(exactly = 1) { borrowerCredit.credit(any(), borrowerAccountId, eur("12000.00")) }
        verify(exactly = 3) { events.emit(any<LendingOutboxMessage>()) }
        verify(exactly = 1) { events.emit(match { it.eventType == LOAN_EXPOSURE_FACT_EVENT }) }
    }

    /**
     * The ledger books the loan asset (money never mutates via `ledger.post`, so this half cannot
     * be "undone" by this fix — #3850 already tracks making the origination claim and the money
     * movement atomic together), but if the borrower has nowhere to receive the money, disbursement
     * must fail loud rather than quietly leave a loan booked with the customer unpaid.
     */
    @Test
    fun `disburse fails when the borrower has no CURRENT account to credit`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns Uni.createFrom().nullItem()

        assertThatThrownBy { service.disburse(app.id, "dave").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("no active")
            .hasMessageContaining("was not paid")

        verify(exactly = 0) { borrowerCredit.credit(any(), any(), any()) }
        // Exactly one emit, not zero: the origination-transition event ("disbursement booked")
        // already committed before the ledger post/credit even run. Only the SECOND event —
        // "loan.disbursed" — is conditional on the borrower actually getting paid.
        verify(exactly = 1) { events.emit(any<LendingOutboxMessage>()) }
        verify(exactly = 0) { events.emit(match { it.eventType == "loan.disbursed" }) }
        verify(exactly = 0) { events.emit(match { it.eventType == LOAN_EXPOSURE_FACT_EVENT }) }
    }

    @Test
    fun `pending borrower credit publishes no disbursement evidence`() = assertUnconfirmedBorrowerCredit("PENDING")

    @Test
    fun `failed borrower credit publishes no disbursement evidence`() = assertUnconfirmedBorrowerCredit("FAILED")

    @Test
    fun `reversed borrower credit publishes no disbursement evidence`() = assertUnconfirmedBorrowerCredit("REVERSED")

    @Test
    fun `unknown borrower credit status publishes no disbursement evidence`() =
        assertUnconfirmedBorrowerCredit("FUTURE_STATUS")

    private fun assertUnconfirmedBorrowerCredit(status: String) {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns Uni.createFrom().item(borrowerAccountId)
        val transactionClient = mockk<TransactionServiceRestClient>()
        val acknowledgement = TransactionAck(UUID.randomUUID(), status)
        every { transactionClient.initiate(any()) } returns Uni.createFrom().item(acknowledgement)
        val adapter = BorrowerCreditClient(transactionClient, clock)
        every { borrowerCredit.credit(any(), any(), any()) } answers {
            adapter.credit(firstArg(), secondArg(), thirdArg())
        }

        assertThatThrownBy { service.disburse(app.id, "dave").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("Borrower credit is not confirmed")

        verify(exactly = 1) {
            transactionClient.initiate(match { it.type == "CREDIT" && it.targetAccountId == borrowerAccountId })
        }
        verify(exactly = 0) { events.emit(match { it.eventType == "loan.disbursed" }) }
        verify(exactly = 0) { events.emit(match { it.eventType == LOAN_EXPOSURE_FACT_EVENT }) }
    }

    /** The transaction-service credit call itself failing must surface, not be swallowed. */
    @Test
    fun `disburse fails when the customer-credit call itself fails`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns
            Uni.createFrom().item(borrowerAccountId)
        every { borrowerCredit.credit(any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("transaction-service unavailable"))

        assertThatThrownBy { service.disburse(app.id, "dave").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)

        // Same shape as the no-account case above: one emit (the transition already committed),
        // and specifically no "loan.disbursed" — that event is the promise the money moved.
        verify(exactly = 1) { events.emit(any<LendingOutboxMessage>()) }
        verify(exactly = 0) { events.emit(match { it.eventType == "loan.disbursed" }) }
        verify(exactly = 0) { events.emit(match { it.eventType == LOAN_EXPOSURE_FACT_EVENT }) }
    }

    @Test
    fun `disburse refuses an application that is not APPROVED`() {
        val app = proposedApplication() // still PROPOSED
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.disburse(app.id, "dave").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("READY_TO_DISBURSE")

        verify(exactly = 0) { loans.save(any()) }
    }

    @Test
    fun `disburse refuses when the disburser is the approver (segregation of duties)`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)

        assertThatThrownBy { service.disburse(app.id, "bob").await().indefinitely() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Segregation of duties")

        verify(exactly = 0) { loans.save(any()) }
    }

    // --- Servicing posting loop: interest accrual ---------------------------------------------------

    private fun runCloseAccrual(runs: com.openbank.lending.infrastructure.servicing.RecordingCloseJobRuns) {
        accrualRuns = runs
        val metrics = com.openbank.libs.observability.DomainMetrics().apply {
            registryInstance = mockk<jakarta.enterprise.inject.Instance<io.micrometer.core.instrument.MeterRegistry>> {
                every { isResolvable } returns false
            }
        }
        mockkStatic(io.quarkus.hibernate.reactive.panache.Panache::class)
        try {
            every {
                io.quarkus.hibernate.reactive.panache.Panache.withSession(any<java.util.function.Supplier<Uni<Void>>>())
            } answers { firstArg<java.util.function.Supplier<Uni<Void>>>().get() }
            com.openbank.lending.infrastructure.servicing.InterestAccrualScheduler(service, 500, clock, metrics, runs)
                .runAccrualPass().await().indefinitely()
        } finally {
            unmockkStatic(io.quarkus.hibernate.reactive.panache.Panache::class)
        }
    }

    @Test
    fun `day close keeps each journal in its actual booking day across midnight`() {
        clock.now = Instant.parse("2026-10-02T21:59:59Z")
        val day = LocalDate.of(2026, 10, 2)
        val loan = LoanId.random()
        val first = unpaidInstallment(loan, UUID.randomUUID()).copy(number = 1, dueDate = day)
        val second = first.copy(id = UUID.randomUUID(), number = 2)
        val posted = mutableListOf<LedgerPosting>()
        every { installments.findAccruable(day, 501) } returns Uni.createFrom().item(listOf(first, second))
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)
        every { ledger.post(any()) } answers {
            posted += firstArg<LedgerPosting>()
            clock.now = Instant.parse("2026-10-02T22:00:01Z")
            Uni.createFrom().item(Unit)
        }
        val runs = com.openbank.lending.infrastructure.servicing.RecordingCloseJobRuns()
        runCloseAccrual(runs)
        assertThat(posted.map { it.accountingDate }).containsExactly(day, day.plusDays(1))
        val job = com.openbank.lending.infrastructure.servicing.LendingCloseJobs.ACCRUAL
        assertThat(runs.runs.getValue(day to job).journalsPosted).isEqualTo(1)
        assertThat(runs.pendingJournals[day.plusDays(1) to job]).isEqualTo(1)
    }

    @Test
    fun `day close retains committed prefix after a later installment fails and retry succeeds`() {
        clock.now = Instant.parse("2026-10-02T12:00:00Z")
        val day = LocalDate.of(2026, 10, 2)
        val loan = LoanId.random()
        val first = unpaidInstallment(loan, UUID.randomUUID()).copy(number = 1, dueDate = day)
        val second = first.copy(id = UUID.randomUUID(), number = 2)
        val committed = mutableSetOf<UUID>()
        val posted = mutableListOf<LedgerPosting>()
        var failSecond = true
        every { installments.findAccruable(day, 501) } answers {
            Uni.createFrom().item(listOf(first, second).filter { it.id !in committed })
        }
        every { installments.markAccrued(any(), any()) } answers {
            committed += firstArg<UUID>()
            Uni.createFrom().item(1)
        }
        every { ledger.post(any()) } answers {
            val posting = firstArg<LedgerPosting>()
            if (posting.reference.endsWith(":2:accrual") && failSecond) {
                failSecond = false
                Uni.createFrom().failure(IllegalStateException("second posting unavailable"))
            } else {
                posted += posting
                Uni.createFrom().item(Unit)
            }
        }
        val runs = com.openbank.lending.infrastructure.servicing.RecordingCloseJobRuns()
        runCatching { runCloseAccrual(runs) }
        val job = com.openbank.lending.infrastructure.servicing.LendingCloseJobs.ACCRUAL
        assertThat(committed).containsExactly(first.id)
        assertThat(runs.runs.getValue(day to job).refused).isEqualTo(1)
        runCloseAccrual(runs)
        assertThat(posted).hasSize(2)
        assertThat(runs.runs.getValue(day to job).refused).isZero()
        assertThat(runs.runs.getValue(day to job).journalsPosted).isEqualTo(2)
        assertThat(runs.runs.getValue(day to job).itemsProcessed).isEqualTo(2)
    }

    @Test
    fun `accrual posts an INTEREST_ACCRUAL per due installment and flags each as accrued`() {
        val loanId = LoanId.random()
        val due = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
            LoanInstallment(
                loanId = loanId,
                number = 2,
                dueDate = firstDue.plusMonths(1),
                openingBalance = eur("11053.81"),
                principal = eur("955.65"),
                interest = eur("110.54"),
                payment = eur("1066.19"),
                closingBalance = eur("10098.16"),
            ),
        )
        val postings = mutableListOf<LedgerPosting>()
        every { installments.findAccruable(any(), any()) } returns Uni.createFrom().item(due)
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }

        val outcome = service.accrueDueInterest(LocalDate.parse("2026-08-01"), 500).await().indefinitely()

        assertThat(outcome.installmentsAccrued).isEqualTo(2)
        // Income is recognized at due date as an accrual (no cash leg), for each installment's interest.
        assertThat(postings.map { it.kind }.toSet()).containsExactly(PostingKind.INTEREST_ACCRUAL)
        assertThat(postings.map { it.amount }).containsExactly(eur("120.00"), eur("110.54"))
        // ADR-0342: dated in the OPEN Prague accounting day, never left for the adapter's UTC fallback.
        assertThat(postings.map { it.accountingDate })
            .containsOnly(com.openbank.libs.domain.calendar.AccountingClock.bank(clock).today())
        verify(exactly = 2) { installments.markAccrued(any(), any()) }
        verify(exactly = 2) { events.emit(any<LendingOutboxMessage>()) }
    }

    @Test
    fun `accrual flags a zero-interest installment without posting to the ledger`() {
        val loanId = LoanId.random()
        val due = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("12000.00"),
                interest = eur("0.00"),
                payment = eur("12000.00"),
                closingBalance = eur("0.00"),
            ),
        )
        every { installments.findAccruable(any(), any()) } returns Uni.createFrom().item(due)
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)

        val outcome = service.accrueDueInterest(LocalDate.parse("2026-08-01"), 500).await().indefinitely()

        assertThat(outcome.installmentsAccrued).isEqualTo(1)
        verify(exactly = 0) { ledger.post(any()) }
        verify(exactly = 1) { installments.markAccrued(any(), any()) }
        verify(exactly = 0) { events.emit(any<LendingOutboxMessage>()) }
    }

    // #13708 review: the drain budget is checked INSIDE a batch, not only between batches.
    @Test
    fun `accrual stops inside a batch once the deadline has passed and reports the pass truncated`() {
        val loanId = LoanId.random()
        val due = (1..3).map { n ->
            LoanInstallment(
                loanId = loanId,
                number = n,
                dueDate = LocalDate.parse("2026-07-01"),
                openingBalance = eur("100.00"),
                principal = eur("100.00"),
                interest = eur("0.00"),
                payment = eur("100.00"),
                closingBalance = eur("0.00"),
            )
        }
        every { installments.findAccruable(any(), any()) } returns Uni.createFrom().item(due)
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)

        val stopped = service.accrueDueInterest(LocalDate.parse("2026-08-01"), 500, clock.instant())
            .await().indefinitely()

        assertThat(stopped.installmentsAccrued).isZero()
        assertThat(stopped.truncated).isTrue()
        verify(exactly = 0) { installments.markAccrued(any(), any()) }
    }

    // ADR-0342: a pass the batch cap cut short must say so, or it is recorded RAN over unbooked interest.
    @Test
    fun `accrual probes one row past the batch and reports a truncated pass`() {
        val loanId = LoanId.random()
        fun zeroInterest(n: Int) = LoanInstallment(
            loanId = loanId,
            number = n,
            dueDate = LocalDate.parse("2026-07-01"),
            openingBalance = eur("100.00"),
            principal = eur("100.00"),
            interest = eur("0.00"),
            payment = eur("100.00"),
            closingBalance = eur("0.00"),
        )
        every { installments.findAccruable(any(), 3) } returns
            Uni.createFrom().item(listOf(zeroInterest(1), zeroInterest(2), zeroInterest(3)))
        every { installments.findAccruable(any(), 4) } returns
            Uni.createFrom().item(listOf(zeroInterest(1), zeroInterest(2), zeroInterest(3)))
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)

        val capped = service.accrueDueInterest(LocalDate.parse("2026-08-01"), 2).await().indefinitely()
        assertThat(capped.installmentsAccrued).isEqualTo(2)
        assertThat(capped.truncated).isTrue()

        val complete = service.accrueDueInterest(LocalDate.parse("2026-08-01"), 3).await().indefinitely()
        assertThat(complete.installmentsAccrued).isEqualTo(3)
        assertThat(complete.truncated).isFalse()
    }

    @Test
    fun `repayment settles the receivable when interest was already accrued`() {
        val loanId = LoanId.random()
        val instId = UUID.randomUUID()
        val installment = LoanInstallment(
            id = instId, loanId = loanId, number = 2, dueDate = firstDue,
            openingBalance = eur("11053.81"), principal = eur("955.65"),
            interest = eur("110.54"), payment = eur("1066.19"), closingBalance = eur("10098.16"),
            interestAccrued = true,
        )
        val postings = mutableListOf<LedgerPosting>()
        // recordRepayment now loads the loan first — a WRITTEN_OFF loan must refuse a recovery (#1245).
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(listOf(installment))
        every { installments.markPaid(instId, any()) } returns Uni.createFrom().item(1)
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        stubBorrowerDebitSucceeds()

        service.recordRepayment(loanId, instId).await().indefinitely()

        // Interest income was already recognized at accrual: the cash only clears the receivable.
        assertThat(postings.map { it.kind })
            .containsExactly(PostingKind.PRINCIPAL_REPAYMENT, PostingKind.INTEREST_SETTLEMENT)
    }

    @Test
    fun `repayment recognizes interest income directly when not yet accrued`() {
        val loanId = LoanId.random()
        val instId = UUID.randomUUID()
        val installment = LoanInstallment(
            id = instId, loanId = loanId, number = 1, dueDate = firstDue,
            openingBalance = eur("12000.00"), principal = eur("946.19"),
            interest = eur("120.00"), payment = eur("1066.19"), closingBalance = eur("11053.81"),
            interestAccrued = false,
        )
        val postings = mutableListOf<LedgerPosting>()
        // recordRepayment now loads the loan first — a WRITTEN_OFF loan must refuse a recovery (#1245).
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(listOf(installment))
        every { installments.markPaid(instId, any()) } returns Uni.createFrom().item(1)
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        stubBorrowerDebitSucceeds()

        service.recordRepayment(loanId, instId).await().indefinitely()

        // Paid before the accrual pass ran: recognize income directly at cash time.
        assertThat(postings.map { it.kind })
            .containsExactly(PostingKind.PRINCIPAL_REPAYMENT, PostingKind.INTEREST)
    }

    private fun stubBorrowerDebitSucceeds() {
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns
            Uni.createFrom().item(borrowerAccountId)
        every { borrowerCredit.debit(any(), any(), any(), any()) } returns Uni.createFrom().item(Unit)
    }

    private fun unpaidInstallment(loanId: LoanId, instId: UUID) = LoanInstallment(
        id = instId, loanId = loanId, number = 3, dueDate = firstDue,
        openingBalance = eur("10098.16"), principal = eur("965.21"),
        interest = eur("100.98"), payment = eur("1066.19"), closingBalance = eur("9132.95"),
        interestAccrued = true,
    )

    @Test
    fun `repayment debits the borrower's current account for principal plus interest before marking it paid`() {
        val loanId = LoanId.random()
        val instId = UUID.randomUUID()
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))
        every { installments.findByLoan(loanId) } returns
            Uni.createFrom().item(listOf(unpaidInstallment(loanId, instId)))
        every { installments.markPaid(instId, any()) } returns Uni.createFrom().item(1)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        stubBorrowerDebitSucceeds()

        service.recordRepayment(loanId, instId).await().indefinitely()

        verifyOrder {
            borrowerCredit.debit(
                "loan:${loanId.value}:inst:3:repayment-debit",
                borrowerAccountId,
                eur("1066.19"),
                "Loan repayment",
            )
            installments.markPaid(instId, any())
            ledger.post(any())
        }
    }

    @Test
    fun `repayment is not recorded when the borrower has no current account to debit`() {
        val loanId = LoanId.random()
        val instId = UUID.randomUUID()
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))
        every { installments.findByLoan(loanId) } returns
            Uni.createFrom().item(listOf(unpaidInstallment(loanId, instId)))
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns Uni.createFrom().nullItem()

        assertThatThrownBy { service.recordRepayment(loanId, instId).await().indefinitely() }
            .hasMessageContaining("no active CURRENT account")

        verify(exactly = 0) { borrowerCredit.debit(any(), any(), any(), any()) }
        verify(exactly = 0) { installments.markPaid(any(), any()) }
        verify(exactly = 0) { ledger.post(any()) }
    }

    @Test
    fun `repayment is not recorded when transaction-service refuses the debit`() {
        val loanId = LoanId.random()
        val instId = UUID.randomUUID()
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))
        every { installments.findByLoan(loanId) } returns
            Uni.createFrom().item(listOf(unpaidInstallment(loanId, instId)))
        every { borrowerAccounts.findCurrentAccount(partyId, "EUR") } returns
            Uni.createFrom().item(borrowerAccountId)
        every { borrowerCredit.debit(any(), any(), any(), any()) } returns
            Uni.createFrom().failure(IllegalStateException("insufficient funds"))

        assertThatThrownBy { service.recordRepayment(loanId, instId).await().indefinitely() }
            .hasMessageContaining("insufficient funds")

        verify(exactly = 0) { installments.markPaid(any(), any()) }
        verify(exactly = 0) { ledger.post(any()) }
    }

    @Test
    fun `party arrears is true when an open loan has an unpaid installment already due`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        every { loans.findByParty(partyId) } returns Uni.createFrom().item(listOf(loan))
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(unpaidInstallment(loanId, UUID.randomUUID()).copy(dueDate = LocalDate.parse("2023-12-01"))),
        )

        assertThat(service.partyHasOverdueLoan(partyId).await().indefinitely()).isTrue()
    }

    @Test
    fun `party arrears ignores a closed loan and a loan whose unpaid installment is not yet due`() {
        val closedId = LoanId.random()
        val currentId = LoanId.random()
        val closed = activeLoan(closedId).copy(status = LoanStatus.CLOSED)
        val current = activeLoan(currentId)
        every { loans.findByParty(partyId) } returns Uni.createFrom().item(listOf(closed, current))
        every { installments.findByLoan(currentId) } returns Uni.createFrom().item(
            listOf(unpaidInstallment(currentId, UUID.randomUUID()).copy(dueDate = LocalDate.parse("2024-02-01"))),
        )

        assertThat(service.partyHasOverdueLoan(partyId).await().indefinitely()).isFalse()
        verify(exactly = 0) { installments.findByLoan(closedId) }
    }

    @Test
    fun `party arrears uses the Prague bank day after midnight while UTC is still the previous date`() {
        // 23:30 UTC on 1 Jan is 00:30 on 2 Jan in Prague. An installment due on 1 Jan is
        // current on the UTC date and one day past due on the bank day.
        clock.now = Instant.parse("2024-01-01T23:30:00Z")
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        every { loans.findByParty(partyId) } returns Uni.createFrom().item(listOf(loan))
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(unpaidInstallment(loanId, UUID.randomUUID()).copy(dueDate = LocalDate.parse("2024-01-01"))),
        )

        assertThat(service.partyHasOverdueLoan(partyId).await().indefinitely()).isTrue()
    }

    private fun activeLoan(loanId: LoanId) = Loan(
        id = loanId,
        applicationId = LoanApplicationId.random(),
        partyId = partyId,
        principal = eur("12000.00"),
        nominalAnnualRate = BigDecimal("0.12"),
        termPeriods = 12,
        method = AmortizationMethod.ANNUITY,
        firstDueDate = firstDue,
        status = LoanStatus.ACTIVE,
        disbursedAt = fixedNow,
        createdAt = fixedNow,
    )

    @Test
    fun `write-off posts the outstanding exposure, marks the loan WRITTEN_OFF and emits an event`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        // Outstanding = opening balance of the first unpaid installment.
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId, number = 1, dueDate = firstDue,
                openingBalance = eur("12000.00"), principal = eur("946.19"),
                interest = eur("120.00"), payment = eur("1066.19"), closingBalance = eur("11053.81"),
                paid = true, paidAt = fixedNow,
            ),
            LoanInstallment(
                loanId = loanId,
                number = 2,
                dueDate = firstDue.plusMonths(1),
                openingBalance = eur("11053.81"),
                principal = eur("955.65"),
                interest = eur("110.54"),
                payment = eur("1066.19"),
                closingBalance = eur("10098.16"),
            ),
        )
        val postingSlot: CapturingSlot<LedgerPosting> = slot()
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { ledger.post(capture(postingSlot)) } returns Uni.createFrom().item(Unit)
        every { loans.update(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }

        val written = service.writeOff(
            loanId,
            WriteOffRequest(writtenOffBy = "carol", reason = "insolvency"),
        ).await().indefinitely()

        assertThat(written.status).isEqualTo(LoanStatus.WRITTEN_OFF)
        // The loss is booked for the remaining exposure, not the original principal.
        assertThat(postingSlot.captured.amount).isEqualTo(eur("11053.81"))
        assertThat(postingSlot.captured.kind).isEqualTo(PostingKind.WRITE_OFF)
        verify(exactly = 1) { ledger.post(any()) }
        verify(exactly = 1) { events.emit(match { it.eventType == "loan.written_off" }) }
        verify(exactly = 1) { events.emit(match { it.eventType == LOAN_EXPOSURE_FACT_EVENT }) }
    }

    @Test
    fun `write-off refuses a loan that is not ACTIVE`() {
        val loanId = LoanId.random()
        every { loans.findById(loanId) } returns
            Uni.createFrom().item(activeLoan(loanId).copy(status = LoanStatus.WRITTEN_OFF))

        assertThatThrownBy {
            service.writeOff(loanId, WriteOffRequest(writtenOffBy = "carol")).await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("derecognized")

        verify(exactly = 0) { ledger.post(any()) }
        verify(exactly = 0) { loans.update(any()) }
    }

    @Test
    fun `write-off refuses a fully-repaid loan with nothing outstanding`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId, number = 1, dueDate = firstDue,
                openingBalance = eur("12000.00"), principal = eur("12000.00"),
                interest = eur("0.00"), payment = eur("12000.00"), closingBalance = eur("0.00"),
                paid = true, paidAt = fixedNow,
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)

        assertThatThrownBy {
            service.writeOff(loanId, WriteOffRequest(writtenOffBy = "carol")).await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("Nothing to write off")

        verify(exactly = 0) { ledger.post(any()) }
        verify(exactly = 0) { loans.update(any()) }
    }

    // --- Reschedule / restructuring (issue #667/#668) ------------------------------------------------

    private fun twoInstallmentSchedule(loanId: LoanId) = listOf(
        LoanInstallment(
            loanId = loanId, number = 1, dueDate = firstDue,
            openingBalance = eur("12000.00"), principal = eur("946.19"),
            interest = eur("120.00"), payment = eur("1066.19"), closingBalance = eur("11053.81"),
            paid = true, paidAt = fixedNow,
        ),
        LoanInstallment(
            loanId = loanId,
            number = 2,
            dueDate = firstDue.plusMonths(1),
            openingBalance = eur("11053.81"),
            principal = eur("955.65"),
            interest = eur("110.54"),
            payment = eur("1066.19"),
            closingBalance = eur("10098.16"),
        ),
    )

    private fun rescheduleRequest(forgiveness: Money = eur("0.00")) = RescheduleRequest(
        newNominalAnnualRate = BigDecimal("0.08"),
        newTermPeriods = 24,
        newFirstDueDate = firstDue.plusMonths(2),
        principalForgiveness = forgiveness,
        reason = "hardship forbearance",
    )

    private fun mockRescheduleHappyPath(loanId: LoanId, loan: Loan, schedule: List<LoanInstallment>) {
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { installments.deleteUnpaid(loanId) } returns Uni.createFrom().item(1)
        every { installments.saveAll(any()) } answers {
            @Suppress("UNCHECKED_CAST")
            Uni.createFrom().item(firstArg<List<LoanInstallment>>())
        }
        every { loans.update(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }
    }

    @Test
    fun `reschedule replaces the unpaid tail, numbering new rows after the highest existing number`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = twoInstallmentSchedule(loanId)
        mockRescheduleHappyPath(loanId, loan, schedule)
        val rowsSlot: CapturingSlot<List<LoanInstallment>> = slot()
        every { installments.saveAll(capture(rowsSlot)) } answers { Uni.createFrom().item(rowsSlot.captured) }

        val result = service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()

        assertThat(result.status).isEqualTo(LoanStatus.ACTIVE)
        verify(exactly = 1) { installments.deleteUnpaid(loanId) }
        // Continue after the HIGHEST existing number (#2), not the paid count (1). This expectation was
        // `2` and that pinned a weaker rule than the code needs: it only protected against colliding with
        // a PAID row, while an unpaid row that was already accrued has likewise posted
        // "loan:<id>:inst:<n>:accrual" — and deleteUnpaid frees its number, so UNIQUE(loan_id, number)
        // does not catch the recycle. The replacement row's own accrual then collapses into the discarded
        // row's journal and the income is never posted (#1245). Never recycling any number is the only
        // rule that holds regardless of accrual state; the cost is gaps, and numbers are identifiers,
        // not a count.
        assertThat(rowsSlot.captured.first().number).isEqualTo(3)
        assertThat(rowsSlot.captured.map { it.number }).isSorted()
        assertThat(rowsSlot.captured).hasSize(24)
        verify(exactly = 0) { ledger.post(match { it.kind == PostingKind.RESCHEDULE_FORGIVENESS }) }
        verify(exactly = 1) { events.emit(match<LendingOutboxMessage> { it.eventType == "loan.rescheduled" }) }
    }

    private val measures = mutableListOf<com.openbank.lending.domain.model.ForbearanceMeasure>()

    private fun recordedAt(loanId: LoanId, stage: Ifrs9Stage) = LoanProvisioningRecord(
        loanId = loanId,
        period = "2026-03-31",
        asOf = LocalDate.of(2026, 3, 31),
        outstandingBalance = eur("20000.00"),
        daysPastDue = 0,
        bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
        stage = stage,
        expectedCreditLoss = eur("0.00"),
        createdAt = OffsetDateTime.now(clock),
        modelVersion = "test-v1",
    )

    @Test
    fun `reschedule records the granted measure with the assessment that stood at grant`() {
        val expected = mapOf(Ifrs9Stage.STAGE_3 to true, Ifrs9Stage.STAGE_2 to false, null to null)
        for ((stage, wasNonPerforming) in expected) {
            measures.clear()
            val loanId = LoanId.random()
            val loan = activeLoan(loanId)
            mockRescheduleHappyPath(loanId, loan, twoInstallmentSchedule(loanId))
            every { provisioning.findLatestByLoan(loanId) } returns
                Uni.createFrom().item(stage?.let { recordedAt(loanId, it) })

            service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()

            val measure = measures.single()
            assertThat(measure.loanId).isEqualTo(loanId)
            assertThat(measure.loanVersion).isEqualTo(loan.version + 1)
            assertThat(measure.wasNonPerforming).isEqualTo(wasNonPerforming)
            assertThat(measure.grantedBy).isEqualTo("carol")
            assertThat(measure.grantedOn)
                .isEqualTo(com.openbank.libs.domain.calendar.AccountingClock.bank(clock).today())
        }
    }

    @Test
    fun `a refused reschedule records no forbearance measure`() {
        val loanId = LoanId.random()
        every { loans.findById(loanId) } returns
            Uni.createFrom().item(activeLoan(loanId).copy(status = LoanStatus.CLOSED))

        assertThatThrownBy {
            service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(measures).isEmpty()
    }

    @Test
    fun `reschedule with principal forgiveness books a RESCHEDULE_FORGIVENESS journal for exactly that amount`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = twoInstallmentSchedule(loanId)
        mockRescheduleHappyPath(loanId, loan, schedule)
        val postingSlot: CapturingSlot<LedgerPosting> = slot()
        every { ledger.post(capture(postingSlot)) } returns Uni.createFrom().item(Unit)

        service.reschedule(loanId, rescheduleRequest(forgiveness = eur("1000.00")), "carol").await().indefinitely()

        assertThat(postingSlot.captured.kind).isEqualTo(PostingKind.RESCHEDULE_FORGIVENESS)
        assertThat(postingSlot.captured.amount).isEqualTo(eur("1000.00"))
        verify(exactly = 1) { ledger.post(any()) }
    }

    @Test
    fun `reschedule persists a bumped loan version so a repeat reschedule never reuses the same idempotency key`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = twoInstallmentSchedule(loanId)
        mockRescheduleHappyPath(loanId, loan, schedule)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        val loanSlot: CapturingSlot<Loan> = slot()
        every { loans.update(capture(loanSlot)) } answers { Uni.createFrom().item(loanSlot.captured) }

        service.reschedule(loanId, rescheduleRequest(forgiveness = eur("1000.00")), "carol").await().indefinitely()

        assertThat(loanSlot.captured.version).isEqualTo(loan.version + 1)
    }

    @Test
    fun `reschedule refuses a loan that is not ACTIVE`() {
        val loanId = LoanId.random()
        every { loans.findById(loanId) } returns
            Uni.createFrom().item(activeLoan(loanId).copy(status = LoanStatus.WRITTEN_OFF))

        assertThatThrownBy {
            service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("ACTIVE")

        verify(exactly = 0) { installments.deleteUnpaid(any()) }
    }

    @Test
    fun `reschedule refuses a fully-repaid loan with nothing outstanding`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId, number = 1, dueDate = firstDue,
                openingBalance = eur("12000.00"), principal = eur("12000.00"),
                interest = eur("0.00"), payment = eur("12000.00"), closingBalance = eur("0.00"),
                paid = true, paidAt = fixedNow,
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)

        assertThatThrownBy {
            service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java).hasMessageContaining("Nothing to reschedule")

        verify(exactly = 0) { installments.deleteUnpaid(any()) }
    }

    @Test
    fun `reschedule refuses forgiveness that exceeds the outstanding balance`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = twoInstallmentSchedule(loanId)
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)

        assertThatThrownBy {
            service.reschedule(loanId, rescheduleRequest(forgiveness = eur("99999.00")), "carol")
                .await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("exceeds outstanding")

        verify(exactly = 0) { ledger.post(any()) }
        verify(exactly = 0) { installments.deleteUnpaid(any()) }
    }

    @Test
    fun `reschedule refuses a blank rescheduler identity`() {
        val loanId = LoanId.random()
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))

        assertThatThrownBy {
            service.reschedule(loanId, rescheduleRequest(), "").await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("identity is required")
    }

    @Test
    fun `reschedule refuses a non-positive new term`() {
        val loanId = LoanId.random()
        every { loans.findById(loanId) } returns Uni.createFrom().item(activeLoan(loanId))

        assertThatThrownBy {
            service.reschedule(loanId, rescheduleRequest().copy(newTermPeriods = 0), "carol").await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("at least one period")
    }

    @Test
    fun `provisioning of a current loan is Stage 1 on the full outstanding balance`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        // One unpaid installment due in the future relative to asOf → DPD 0.
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // No collateral registered: LGD must stay the flat, unadjusted placeholder (no regression).
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(emptyList())

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        assertThat(snapshot.daysPastDue).isEqualTo(0)
        assertThat(snapshot.stage).isEqualTo(Ifrs9Stage.STAGE_1)
        assertThat(snapshot.outstandingBalance).isEqualTo(eur("12000.00"))
        // Stage 1 ECL = 0.02 * 0.45 * 12000 = 108.00
        assertThat(snapshot.expectedCreditLoss).isEqualTo(eur("108.00"))
    }

    // --- Collateral-adjusted LGD (ADR-0028 D1, first increment) -----------------------------------

    // APPROVED by default: these tests validate the LGD math, not the four-eyes gate (that is covered
    // separately below, "Collateral four-eyes" — ADR-0028 follow-up, issue #621).
    private fun collateralItem(
        loanId: LoanId,
        marketValue: Money,
        haircut: BigDecimal,
        type: CollateralType,
        status: CollateralStatus = CollateralStatus.APPROVED,
    ) = Collateral(
        loanId = loanId,
        type = type,
        marketValue = marketValue,
        haircut = haircut,
        valuedAt = fixedNow,
        status = status,
        registeredBy = "officer-1",
        decidedBy = if (status == CollateralStatus.PENDING) null else "risk-1",
        decidedAt = if (status == CollateralStatus.PENDING) null else fixedNow,
        createdAt = fixedNow,
    )

    @Test
    fun `registered collateral reduces the ECL proportionally to its haircut-adjusted cover`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // Real estate, declared 15000.00, 20% haircut -> haircut-adjusted cover = 12000.00.
        // Coverage ratio = 12000 / 12000 = 1.00 -> effective LGD = max(0, 0.45 - 1.00) = 0.
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(collateralItem(loanId, eur("15000.00"), BigDecimal("0.20"), CollateralType.REAL_ESTATE)),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        assertThat(snapshot.expectedCreditLoss.isZero()).isTrue()
    }

    @Test
    fun `partial collateral cover reduces but does not zero out the ECL`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // Vehicle, declared 5000.00, 40% haircut -> haircut-adjusted cover = 3000.00.
        // Coverage ratio = 3000 / 12000 = 0.25 -> effective LGD = 0.45 - 0.25 = 0.20.
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE)),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        // Stage 1 ECL = 0.02 * 0.20 * 12000 = 48.00 (versus the unsecured 108.00).
        assertThat(snapshot.expectedCreditLoss).isEqualTo(eur("48.00"))
    }

    @Test
    fun `multiple collateral items sum their haircut-adjusted value before reducing LGD`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // Vehicle 5000.00 @ 40% haircut = 3000.00, plus cash deposit 2000.00 @ 0% haircut = 2000.00.
        // Summed haircut-adjusted cover = 5000.00. Coverage ratio = 5000/12000 -> LGD 0.45 - 0.41(6..) ~ 0.0333.
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(
                collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE),
                collateralItem(loanId, eur("2000.00"), BigDecimal.ZERO, CollateralType.CASH_DEPOSIT),
            ),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        // effective LGD = 0.45 - (5000/12000) = 0.45 - 0.416666... = 0.033333...
        // ECL = 0.02 * 0.033333... * 12000 = 8.00
        assertThat(snapshot.expectedCreditLoss).isEqualTo(eur("8.00"))
    }

    @Test
    fun `haircut-adjusted collateral exceeding exposure floors ECL at zero, never negative`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // Massively over-collateralized: 100000.00 cash, zero haircut, far exceeds the 12000.00 exposure.
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(collateralItem(loanId, eur("100000.00"), BigDecimal.ZERO, CollateralType.CASH_DEPOSIT)),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        assertThat(snapshot.expectedCreditLoss.isZero()).isTrue()
        assertThat(snapshot.expectedCreditLoss.isNegative()).isFalse()
    }

    @Test
    fun `PENDING collateral is not consulted by the ECL calc`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // Fully-covering collateral, but still PENDING (maker registered it, no checker decided yet):
        // must NOT reduce LGD -- same ECL as if no collateral were registered at all (108.00).
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(
                collateralItem(
                    loanId,
                    eur("15000.00"),
                    BigDecimal("0.20"),
                    CollateralType.REAL_ESTATE,
                    status = CollateralStatus.PENDING,
                ),
            ),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        assertThat(snapshot.expectedCreditLoss).isEqualTo(eur("108.00"))
    }

    @Test
    fun `REJECTED collateral is not consulted by the ECL calc`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(
                collateralItem(
                    loanId,
                    eur("15000.00"),
                    BigDecimal("0.20"),
                    CollateralType.REAL_ESTATE,
                    status = CollateralStatus.REJECTED,
                ),
            ),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        assertThat(snapshot.expectedCreditLoss).isEqualTo(eur("108.00"))
    }

    @Test
    fun `a mix of APPROVED and PENDING collateral only sums the APPROVED item`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal("0.02"),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // APPROVED vehicle (3000.00 cover) + a PENDING real-estate item that would fully cover the
        // exposure on its own -- only the approved 3000.00 must count.
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(
            listOf(
                collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE),
                collateralItem(
                    loanId,
                    eur("15000.00"),
                    BigDecimal("0.20"),
                    CollateralType.REAL_ESTATE,
                    status = CollateralStatus.PENDING,
                ),
            ),
        )

        val snapshot = service.assess(loanId, LocalDate.parse("2026-06-01")).await().indefinitely()

        // Coverage ratio = 3000/12000 = 0.25 -> effective LGD = 0.45 - 0.25 = 0.20.
        // ECL = 0.02 * 0.20 * 12000 = 48.00.
        assertThat(snapshot.expectedCreditLoss).isEqualTo(eur("48.00"))
    }

    // --- Collateral four-eyes (ADR-0028 follow-up, issue #621) --------------------------------------

    @Test
    fun `register captures the maker and defaults to PENDING`() {
        val loanId = LoanId.random()
        val request = CollateralRequest(
            type = CollateralType.VEHICLE,
            marketValue = eur("5000.00"),
            haircut = BigDecimal("0.40"),
        )
        every { valuation.revalue("VEHICLE", eur("5000.00")) } returns Uni.createFrom().item(eur("5000.00"))
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(emptyList())
        val saved = slot<Collateral>()
        every { collateral.save(capture(saved)) } answers { Uni.createFrom().item(saved.captured) }

        val result = service.register(loanId, request, "officer-1").await().indefinitely()

        assertThat(result.status).isEqualTo(CollateralStatus.PENDING)
        assertThat(result.registeredBy).isEqualTo("officer-1")
        assertThat(result.decidedBy).isNull()
        assertThat(saved.captured.status).isEqualTo(CollateralStatus.PENDING)
        assertThat(saved.captured.registeredBy).isEqualTo("officer-1")
    }

    @Test
    fun `register rejects a blank registrant identity`() {
        val loanId = LoanId.random()
        val request = CollateralRequest(type = CollateralType.VEHICLE, marketValue = eur("5000.00"))

        assertThatThrownBy { service.register(loanId, request, "").await().indefinitely() }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a retried register with the same tuple replays the original PENDING collateral`() {
        // ADR-0297 (#8351): a retried POST with an identical caller tuple must not stack a
        // duplicate PENDING row that a checker could approve twice.
        val loanId = LoanId.random()
        val request = CollateralRequest(
            type = CollateralType.VEHICLE,
            description = "van",
            marketValue = eur("5000.00"),
            haircut = BigDecimal("0.40"),
        )
        val original = collateralItem(
            loanId,
            eur("5000.00"),
            BigDecimal("0.40"),
            CollateralType.VEHICLE,
            status = CollateralStatus.PENDING,
        ).copy(description = "van")
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(listOf(original))

        val result = service.register(loanId, request, "officer-1").await().indefinitely()

        assertThat(result.id).isEqualTo(original.id)
        verify(exactly = 0) { collateral.save(any()) }
    }

    @Test
    fun `a register after the original was decided is a legitimate new registration`() {
        val loanId = LoanId.random()
        val request = CollateralRequest(
            type = CollateralType.VEHICLE,
            description = "van",
            marketValue = eur("5000.00"),
            haircut = BigDecimal("0.40"),
        )
        val decided = collateralItem(
            loanId,
            eur("5000.00"),
            BigDecimal("0.40"),
            CollateralType.VEHICLE,
            status = CollateralStatus.APPROVED,
        ).copy(description = "van")
        every { collateral.findByLoan(loanId) } returns Uni.createFrom().item(listOf(decided))
        every { valuation.revalue("VEHICLE", eur("5000.00")) } returns Uni.createFrom().item(eur("5000.00"))
        val saved = slot<Collateral>()
        every { collateral.save(capture(saved)) } answers { Uni.createFrom().item(saved.captured) }

        val result = service.register(loanId, request, "officer-1").await().indefinitely()

        assertThat(result.id).isNotEqualTo(decided.id)
        verify(exactly = 1) { collateral.save(any()) }
    }

    @Test
    fun `a checker distinct from the maker can approve a pending collateral registration`() {
        val id = CollateralId.random()
        val loanId = LoanId.random()
        val pending = collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE)
            .copy(id = id, status = CollateralStatus.PENDING, registeredBy = "officer-1", decidedBy = null)
        every { collateral.findById(id) } returns Uni.createFrom().item(pending)
        val updated = slot<Collateral>()
        every { collateral.update(capture(updated)) } answers { Uni.createFrom().item(updated.captured) }

        val result = service.decide(id, CollateralDecisionRequest(approve = true), "risk-1").await().indefinitely()

        assertThat(result.status).isEqualTo(CollateralStatus.APPROVED)
        assertThat(result.decidedBy).isEqualTo("risk-1")
    }

    @Test
    fun `a checker can reject a pending collateral registration`() {
        val id = CollateralId.random()
        val loanId = LoanId.random()
        val pending = collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE)
            .copy(id = id, status = CollateralStatus.PENDING, registeredBy = "officer-1", decidedBy = null)
        every { collateral.findById(id) } returns Uni.createFrom().item(pending)
        val updated = slot<Collateral>()
        every { collateral.update(capture(updated)) } answers { Uni.createFrom().item(updated.captured) }

        val result = service.decide(id, CollateralDecisionRequest(approve = false), "risk-1").await().indefinitely()

        assertThat(result.status).isEqualTo(CollateralStatus.REJECTED)
    }

    @Test
    fun `a maker cannot approve their own collateral registration (four-eyes)`() {
        val id = CollateralId.random()
        val loanId = LoanId.random()
        val pending = collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE)
            .copy(id = id, status = CollateralStatus.PENDING, registeredBy = "officer-1", decidedBy = null)
        every { collateral.findById(id) } returns Uni.createFrom().item(pending)

        assertThatThrownBy {
            service.decide(id, CollateralDecisionRequest(approve = true), "officer-1").await().indefinitely()
        }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Four-eyes violation")
        verify(exactly = 0) { collateral.update(any()) }
    }

    @Test
    fun `decide fails for an unknown collateral id`() {
        val id = CollateralId.random()
        every { collateral.findById(id) } returns Uni.createFrom().nullItem()

        assertThatThrownBy {
            service.decide(id, CollateralDecisionRequest(approve = true), "risk-1").await().indefinitely()
        }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `decide fails for a collateral registration that already has a decision`() {
        val id = CollateralId.random()
        val loanId = LoanId.random()
        val alreadyApproved = collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE)
            .copy(id = id, status = CollateralStatus.APPROVED, registeredBy = "officer-1", decidedBy = "risk-1")
        every { collateral.findById(id) } returns Uni.createFrom().item(alreadyApproved)

        assertThatThrownBy {
            service.decide(id, CollateralDecisionRequest(approve = true), "risk-2").await().indefinitely()
        }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("not awaiting a decision")
    }

    @Test
    fun `decide rejects a blank decider identity`() {
        val id = CollateralId.random()
        val loanId = LoanId.random()
        val pending = collateralItem(loanId, eur("5000.00"), BigDecimal("0.40"), CollateralType.VEHICLE)
            .copy(id = id, status = CollateralStatus.PENDING, registeredBy = "officer-1", decidedBy = null)
        every { collateral.findById(id) } returns Uni.createFrom().item(pending)

        assertThatThrownBy {
            service.decide(id, CollateralDecisionRequest(approve = true), "").await().indefinitely()
        }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    // --- Provisioning cycle: scheduled delta-vs-prior-period posting ---------------------------------

    private fun currentLoanWithSchedule(loanId: LoanId): Pair<Loan, List<LoanInstallment>> {
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        return loan to schedule
    }

    private fun mockRiskParameters(loan: Loan, pd12m: String) {
        every { riskParameters.parametersFor(loan, eur("12000.00")) } returns Uni.createFrom().item(
            EclInputs(
                pd12Month = BigDecimal(pd12m),
                pdLifetime = BigDecimal("0.20"),
                lgd = BigDecimal("0.45"),
                exposureAtDefault = eur("12000.00"),
                modelVersion = "test-model-v1",
            ),
        )
        // No collateral registered on these loans: LGD stays the flat placeholder (no regression).
        every { collateral.findByLoan(loan.id) } returns Uni.createFrom().item(emptyList())
    }

    @Test
    fun `provisioning fails when the same unprovisioned batch repeats`() {
        val (loan, _) = currentLoanWithSchedule(LoanId.random())
        every { loans.findUnprovisioned("2026-06", 1) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan.copy(status = LoanStatus.CLOSED))

        assertThatThrownBy {
            service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 1)
                .await().indefinitely()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("made no progress")

        verify(exactly = 2) { loans.findUnprovisioned("2026-06", 1) }
        verify(exactly = 0) { provisioning.save(any()) }
    }

    @Test
    fun `provisioning drains past forty distinct batches before reporting success`() {
        val (loan, _) = currentLoanWithSchedule(LoanId.random())
        val loansForPass = List(41) { loan.copy(id = LoanId.random()) }
        every { loans.findUnprovisioned("2026-06", 1) } returnsMany
            (loansForPass.map { Uni.createFrom().item(listOf(it)) } + Uni.createFrom().item(emptyList<Loan>()))
        every { loans.findById(any()) } answers {
            Uni.createFrom().item(loan.copy(id = firstArg(), status = LoanStatus.CLOSED))
        }

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 1)
            .await().indefinitely()

        assertThat(outcome.loansAssessed).isEqualTo(41)
        assertThat(outcome.journalsQueued).isZero()
        verify(exactly = 42) { loans.findUnprovisioned("2026-06", 1) }
    }

    @Test
    fun `provisioning drains subsequent batches and a completed rerun posts nothing`() {
        val first = currentLoanWithSchedule(LoanId.random())
        val second = currentLoanWithSchedule(LoanId.random())
        val savedRecords = mutableListOf<LoanProvisioningRecord>()
        val postings = mutableListOf<LedgerPosting>()
        every { loans.findUnprovisioned("2026-06", 1) } returnsMany listOf(
            Uni.createFrom().item(listOf(first.first)),
            Uni.createFrom().item(listOf(second.first)),
            Uni.createFrom().item(emptyList<Loan>()),
        )
        listOf(first, second).forEach { (loan, schedule) ->
            every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
            every { installments.findByLoan(loan.id) } returns Uni.createFrom().item(schedule)
            every { provisioning.findByLoanAndPeriod(loan.id, "2026-06") } returns Uni.createFrom().nullItem()
            every { provisioning.findLatestByLoan(loan.id) } returns Uni.createFrom().nullItem()
            mockRiskParameters(loan, "0.02")
        }
        every { provisioning.save(capture(savedRecords)) } answers { Uni.createFrom().item(savedRecords.last()) }
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 1)
            .await().indefinitely()
        assertThat(outcome.loansAssessed).isEqualTo(2)
        assertThat(outcome.journalsQueued).isEqualTo(2)
        assertThat(savedRecords.map { it.loanId }).containsExactly(first.first.id, second.first.id)
        assertThat(postings).hasSize(2)

        val rerun = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 1)
            .await().indefinitely()
        assertThat(rerun.loansAssessed).isZero()
        assertThat(rerun.journalsQueued).isZero()
        assertThat(savedRecords).hasSize(2)
        assertThat(postings).hasSize(2)
        verify(exactly = 4) { loans.findUnprovisioned("2026-06", 1) }
    }

    @Test
    fun `first provisioning cycle for a loan posts the full ECL as the delta`() {
        val loanId = LoanId.random()
        val (loan, schedule) = currentLoanWithSchedule(loanId)
        val postings = mutableListOf<LedgerPosting>()
        val savedRecords = mutableListOf<LoanProvisioningRecord>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().nullItem()
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(capture(savedRecords)) } answers { Uni.createFrom().item(savedRecords.last()) }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500)
            .await().indefinitely()

        assertThat(outcome.loansAssessed).isEqualTo(1)
        assertThat(outcome.journalsQueued).isEqualTo(1)
        // No prior period: the whole Stage 1 ECL (108.00) is the delta, never a partial amount.
        assertThat(postings).hasSize(1)
        assertThat(postings.single().kind).isEqualTo(PostingKind.PROVISIONING)
        assertThat(postings.single().amount).isEqualTo(eur("108.00"))
        assertThat(postings.single().reference).isEqualTo("loan:${loanId.value}:provisioning:2026-06")
        assertThat(savedRecords.single().expectedCreditLoss).isEqualTo(eur("108.00"))
        verify(exactly = 1) { events.emit(any<LendingOutboxMessage>()) }
    }

    @Test
    fun `provisioning cycle posts only the increase since the prior period`() {
        val loanId = LoanId.random()
        val (loan, schedule) = currentLoanWithSchedule(loanId)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-05",
            asOf = LocalDate.parse("2026-05-01"),
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        val postings = mutableListOf<LedgerPosting>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        // Deteriorated: higher 12m PD this cycle, so the ECL (and thus the delta) increases.
        mockRiskParameters(loan, "0.04")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500)
            .await().indefinitely()

        // New ECL = 0.04 * 0.45 * 12000 = 216.00; prior = 108.00 -> delta = +108.00, not the full 216.00.
        assertThat(outcome.journalsQueued).isEqualTo(1)
        assertThat(postings.single().amount).isEqualTo(eur("108.00"))
        assertThat(postings.single().amount.isPositive()).isTrue()
    }

    @Test
    fun `provisioning cycle posts a negative delta when risk improves (partial release)`() {
        val loanId = LoanId.random()
        val (loan, schedule) = currentLoanWithSchedule(loanId)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-05",
            asOf = LocalDate.parse("2026-05-01"),
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("216.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        val postings = mutableListOf<LedgerPosting>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { ledger.post(capture(postings)) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(any<LendingOutboxMessage>()) } answers {
            val message = firstArg<LendingOutboxMessage>()
            if (message.eventType == "lending.allowance.posting") {
                val tree = com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload)
                ledger.post(
                    LedgerPosting(
                        tree["reference"].asText(),
                        UUID.fromString(tree["partyId"].asText()),
                        Money.of(tree["amount"].decimalValue().setScale(2), tree["currency"].asText()),
                        com.openbank.lending.application.port.out.PostingKind.PROVISIONING,
                        LocalDate.parse(tree["accountingDate"].asText()),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
        }

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500)
            .await().indefinitely()

        // New ECL = 108.00; prior = 216.00 -> delta = -108.00 (a release).
        assertThat(outcome.journalsQueued).isEqualTo(1)
        assertThat(postings.single().amount).isEqualTo(eur("-108.00"))
        assertThat(postings.single().amount.isNegative()).isTrue()
    }

    @Test
    fun `provisioning cycle posts nothing and skips the event when the ECL is unchanged`() {
        val loanId = LoanId.random()
        val (loan, schedule) = currentLoanWithSchedule(loanId)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-05",
            asOf = LocalDate.parse("2026-05-01"),
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500)
            .await().indefinitely()

        assertThat(outcome.loansAssessed).isEqualTo(1)
        assertThat(outcome.journalsQueued).isEqualTo(0)
        verify(exactly = 0) { ledger.post(any()) }
        verify(exactly = 0) { events.emit(any<LendingOutboxMessage>()) }
        verify(exactly = 1) { provisioning.save(any()) }
    }

    @Test
    fun `provisioning cycle emits loan stage_changed only on a genuine stage transition`() {
        val loanId = LoanId.random()
        val loan = Loan(
            id = loanId,
            applicationId = LoanApplicationId.random(),
            partyId = partyId,
            principal = eur("12000.00"),
            nominalAnnualRate = BigDecimal("0.12"),
            termPeriods = 12,
            method = AmortizationMethod.ANNUITY,
            firstDueDate = firstDue,
            disbursedAt = fixedNow,
            createdAt = fixedNow,
        )
        // Due 2026-06-30, assessed 40 days later => DPD 40 > 30-day SICR threshold => Stage 2 (prior: Stage 1).
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val asOf = firstDue.plusDays(40)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-06",
            asOf = firstDue,
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-08") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.runProvisioningCycle("2026-08", asOf, 500).await().indefinitely()

        // single{} asserts exactly one stage_changed event was emitted.
        val payload = emitted.single { it.eventType == "loan.stage_changed" }.payload
        assertStageChangedEnvelope(payload, loanId, loan.partyId)
    }

    /**
     * The stage_changed envelope invariants — each line is a consumer's load-bearing field:
     * anacredit's LoanStageEventConsumer classifies on the BODY-level eventType (the Pact contract
     * pins it), ADR-0220 D1's vulnerable-customer exclusion keys on partyId.
     */
    private fun assertStageChangedEnvelope(payload: String, loanId: LoanId, partyId: UUID) {
        assertThat(payload).contains(""""eventType":"loan.stage_changed"""")
        assertThat(payload).contains(""""loanId":"${loanId.value}"""")
        assertThat(payload).contains(""""previousStage":"STAGE_1"""")
        assertThat(payload).contains(""""newStage":"STAGE_2"""")
        assertThat(payload).contains(""""daysPastDue":40""")
        assertThat(payload)
            .describedAs("adverse-state consumers key on partyId; without it this event is unusable to them")
            .contains(""""partyId":"$partyId"""")
    }

    @Test
    fun `provisioning cycle does not emit loan stage_changed when the stage is unchanged`() {
        val loanId = LoanId.random()
        val (loan, schedule) = currentLoanWithSchedule(loanId)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-05",
            asOf = LocalDate.parse("2026-05-01"),
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        // Same PD as the prior period's baseline: Stage 1 -> Stage 1, zero ECL delta.
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500).await().indefinitely()

        assertThat(emitted.filter { it.eventType == "loan.stage_changed" }).isEmpty()
    }

    @Test
    fun `first provisioning cycle for a loan never emits loan stage_changed (no prior stage to compare)`() {
        val loanId = LoanId.random()
        val (loan, schedule) = currentLoanWithSchedule(loanId)
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().nullItem()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500).await().indefinitely()

        assertThat(emitted.filter { it.eventType == "loan.stage_changed" }).isEmpty()
        assertThat(emitted.filter { it.eventType == "lending.allowance.posting" }).hasSize(1)
        assertThat(emitted.filter { it.eventType == "loan.provisioned" }).isEmpty()
    }

    @Test
    fun `provisioning cycle is idempotent - a loan already provisioned this period is skipped`() {
        val loanId = LoanId.random()
        val (loan, _) = currentLoanWithSchedule(loanId)
        val already = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-06",
            asOf = LocalDate.parse("2026-06-01"),
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { provisioning.findByLoanAndPeriod(loanId, "2026-06") } returns Uni.createFrom().item(already)

        val outcome = service.runProvisioningCycle("2026-06", LocalDate.parse("2026-06-01"), 500)
            .await().indefinitely()

        assertThat(outcome.loansAssessed).isEqualTo(1)
        assertThat(outcome.journalsQueued).isEqualTo(0)
        verify(exactly = 0) { installments.findByLoan(any()) }
        verify(exactly = 0) { ledger.post(any()) }
        verify(exactly = 0) { provisioning.save(any()) }
    }

    // --- #3914: business event time on the six payloads that carried none -------------------------
    //
    // Without `occurredAt`, `AuditConsumer.eventTime()` returns null and `audit_entries.occurred_at`
    // stores the CONSUMER's ingest time as the business time (GDPR Art. 30 "when", DORA Art. 17
    // evidence) — arbitrarily wrong under consumer lag or a replay.
    //
    // Every assertion is an EXACT expected instant, parsed back out of the JSON. Never
    // `isNotNull()`: that passes against `Instant.EPOCH`. Never a substring/emptiness check on the
    // raw text: Jackson's `asText()` yields the four-character string "null" for a JSON null, which
    // passes every existence check. The `Instant.parse` round-trip also proves the value is in the
    // Z-normalised form the consumer can actually parse.

    private val expectedEventTime: Instant = Instant.parse("2024-01-01T00:00:00Z")

    private fun occurredAtOf(message: LendingOutboxMessage): Instant = Instant.parse(
        com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload).get("occurredAt").asText(),
    )

    @Test
    fun `loan disbursed carries the disbursement instant as occurredAt`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)
        stubBorrowerCreditSucceeds()

        val loan = service.disburse(app.id, "dave").await().indefinitely()

        val disbursed = emitted.single { it.eventType == "loan.disbursed" }
        assertThat(occurredAtOf(disbursed)).isEqualTo(loan.disbursedAt.toInstant())
        assertThat(occurredAtOf(disbursed)).isEqualTo(expectedEventTime)
    }

    // ── ADR-0314 D5: loan rate terms ──────────────────────────────────────────────────────────

    private val floating = LoanRateTerms(
        rateType = LoanRateType.FLOATING,
        rateIndex = LoanRateIndex.PRIBOR_3M,
        spread = BigDecimal("0.025"),
        resetFrequencyMonths = 3,
        nextResetDate = firstDue.plusMonths(3),
    )

    private fun serviceWith(config: OriginationConfig) = LendingService(
        applications, loans, installments, collateral, ledger,
        valuation, riskParameters, events, clock, provisioning,
        CompliancePackGuard(CompliancePackRegistry(), clock, enforced = false),
        config,
        NoOpOriginationWorkflowPort(),
        OriginationDecisionService(
            mockk<com.openbank.lending.application.port.out.CreditBureauPort> {
                every { assess(any(), any()) } returns Uni.createFrom().item(
                    com.openbank.lending.application.port.out.CreditAssessment(null, false, "test-bureau", true),
                )
            },
            StarterCreditPolicy(),
            CompliancePackGuard(CompliancePackRegistry(), clock, enforced = false),
            clock,
        ),
        borrowerAccounts,
        borrowerCredit,
        catalogLoanProfiles,
    )

    @Test
    fun `a FLOATING application is refused while floating-rate origination is off`() {
        // The default. Nothing reprices a floating loan at its reset date yet, so booking one would
        // create a rate that silently never moves.
        assertThatThrownBy {
            service.apply(sampleRequest().copy(rateTerms = floating), "alice").await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("not enabled")
        verify(exactly = 0) { applications.save(any()) }
    }

    @Test
    fun `a FLOATING application is accepted when enabled and keeps its terms`() {
        val slot: CapturingSlot<LoanApplication> = slot()
        every { applications.save(capture(slot)) } answers { Uni.createFrom().item(slot.captured) }

        val result = serviceWith(OriginationConfig(autoApprove = false, floatingRateEnabled = true))
            .apply(sampleRequest().copy(rateTerms = floating), "alice").await().indefinitely()

        assertThat(result.rateTerms).isEqualTo(floating)
    }

    @Test
    fun `malformed rate terms are refused before anything is saved`() {
        val enabled = serviceWith(OriginationConfig(autoApprove = false, floatingRateEnabled = true))
        listOf(
            LoanRateTerms(rateType = LoanRateType.FIXED, rateIndex = LoanRateIndex.CZEONIA),
            floating.copy(spread = null),
            floating.copy(resetFrequencyMonths = 2),
            floating.copy(nextResetDate = firstDue.minusDays(1)),
        ).forEach { bad ->
            assertThatThrownBy {
                enabled.apply(sampleRequest().copy(rateTerms = bad), "alice").await().indefinitely()
            }.describedAs(bad.toString()).isInstanceOf(IllegalArgumentException::class.java)
        }
        verify(exactly = 0) { applications.save(any()) }
    }

    @Test
    fun `a catalog loan cannot be FLOATING`() {
        val offeringId = UUID.fromString("10000000-0000-0000-0000-000000000099")
        every { catalogLoanProfiles.resolvePublished(offeringId) } returns Uni.createFrom().item(
            CatalogLoanProfile(
                CatalogLoanSnapshot(offeringId, UUID.randomUUID(), "c".repeat(64), 2),
                "EUR",
                12,
                AmortizationMethod.ANNUITY,
                BigDecimal("0.0699"),
                null,
                null,
            ),
        )

        assertThatThrownBy {
            serviceWith(OriginationConfig(autoApprove = false, floatingRateEnabled = true))
                .apply(sampleRequest().copy(catalogOfferingId = offeringId, rateTerms = floating), "alice")
                .await().indefinitely()
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `disbursement carries the rate terms onto the loan and into loan disbursed`() {
        val app = proposedApplication().copy(
            status = OriginationState.READY_TO_DISBURSE,
            decidedBy = "bob",
            rateTerms = floating,
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)
        stubBorrowerCreditSucceeds()

        val loan = service.disburse(app.id, "dave").await().indefinitely()

        assertThat(loan.rateTerms).isEqualTo(floating)
        val json = com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(emitted.single { it.eventType == "loan.disbursed" }.payload)
        assertThat(json["rateType"].asText()).isEqualTo("FLOATING")
        assertThat(json["rateIndex"].asText()).isEqualTo("PRIBOR_3M")
        assertThat(json["spread"].asText()).isEqualTo("0.025")
        assertThat(json["resetFrequencyMonths"].asInt()).isEqualTo(3)
        assertThat(json["nextResetDate"].asText()).isEqualTo(firstDue.plusMonths(3).toString())
    }

    @Test
    fun `a FIXED loan disbursed says FIXED with null floating terms`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)
        stubBorrowerCreditSucceeds()

        service.disburse(app.id, "dave").await().indefinitely()

        val json = com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(emitted.single { it.eventType == "loan.disbursed" }.payload)
        assertThat(json["rateType"].asText()).isEqualTo("FIXED")
        // JSON null, not the string "null": isNull on the node, never asText().
        assertThat(json["rateIndex"].isNull).isTrue()
        assertThat(json["nextResetDate"].isNull).isTrue()
    }

    @Test
    fun `loan interest_accrued carries the accrual instant as occurredAt`() {
        val loanId = LoanId.random()
        val due = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { installments.findAccruable(any(), any()) } returns Uni.createFrom().item(due)
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.accrueDueInterest(LocalDate.parse("2026-08-01"), 500).await().indefinitely()

        assertThat(occurredAtOf(emitted.single { it.eventType == "loan.interest_accrued" }))
            .isEqualTo(expectedEventTime)
    }

    @Test
    fun `loan written_off carries the derecognition instant as occurredAt`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { loans.update(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.writeOff(loanId, WriteOffRequest(writtenOffBy = "carol", reason = "insolvency"))
            .await().indefinitely()

        assertThat(occurredAtOf(emitted.single { it.eventType == "loan.written_off" }))
            .isEqualTo(expectedEventTime)
    }

    @Test
    fun `loan rescheduled carries the reschedule instant as occurredAt`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = twoInstallmentSchedule(loanId)
        mockRescheduleHappyPath(loanId, loan, schedule)
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        val updated = service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()

        assertThat(occurredAtOf(emitted.single { it.eventType == "loan.rescheduled" }))
            .isEqualTo(expectedEventTime)
        val payload = emitted.single { it.eventType == LOAN_EXPOSURE_FACT_EVENT }.payload
        val fact = com.fasterxml.jackson.databind.ObjectMapper().readTree(payload)
        assertThat(fact.path("kind").asText()).isEqualTo("RESCHEDULED")
        assertThat(fact.path("effectiveAt").asText()).isEqualTo(expectedEventTime.toString())
        assertThat(fact.path("loanStatus").asText()).isEqualTo(updated.status.name)
        assertThat(fact.path("scheduleVersion").asLong()).isEqualTo(updated.version.toLong())
    }

    @Test
    fun `loan stage_changed and loan provisioned carry the provisioning-cycle instant as occurredAt`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val asOf = firstDue.plusDays(40)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-06",
            asOf = firstDue,
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-08") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.runProvisioningCycle("2026-08", asOf, 500).await().indefinitely()

        // Both events describe the same provisioning cycle, so both carry that cycle's instant —
        // NOT `asOf`, which is the accounting DATE and a different fact.
        assertThat(occurredAtOf(emitted.single { it.eventType == "loan.stage_changed" }))
            .isEqualTo(expectedEventTime)
        assertThat(occurredAtOf(preparedProvisionedEvidence(emitted)))
            .isEqualTo(expectedEventTime)
    }

    // --- sourceService (issue #3994/#5256, fleet follow-up to #5255 and the eighteen prior slices) ---
    //
    // `sourceService` is the strongest (EVENT-sourced) attribution `AuditConsumer.resolveSourceService`
    // reads. `EventAttribution.TopicAttribution` already maps `openbank.lending.events` ->
    // `lending-service` correctly, but only as TOPIC-sourced — and audit-service subscribes to that
    // topic today (`openbank-audit-service`'s `application.yaml` consumed-topics list; all nine lending
    // event types share this single outbox channel/topic, `KafkaLendingOutboxEventPublisher`'s
    // `lending-events-out` -> `openbank.lending.events`), so this is a live attribution upgrade for
    // every event type below, not a forward-looking one. lending-service is a money-path service
    // (`rules.yaml: money_path_services`).
    //
    // The literal value is `"lending"`, matching the 3 event types that already carried it before this
    // PR (`credit.application.transition`, `credit.decision.evaluated`, `credit.loan.transition`) —
    // not `"lending-service"`, the string `EventAttribution`'s topic-fallback table uses for this
    // producer. That is a pre-existing inconsistency this PR preserves rather than introduces: every
    // lending-service event now agrees with every OTHER lending-service event, which is a strictly
    // better state than adding a second, different self-reported string for these six.

    private fun sourceServiceOf(message: LendingOutboxMessage): String =
        com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload).get("sourceService").asText()

    private fun fieldOf(message: LendingOutboxMessage, field: String): String? =
        com.fasterxml.jackson.databind.ObjectMapper().readTree(message.payload).get(field)?.asText()

    /**
     * The wire identity of one event (#8893): the sink keys `bronze_events` on
     * `(aggregate_type, aggregate_id)` and falls back to `partyId` when the payload settles neither,
     * so asserting the pair is asserting that one borrower's loans stay distinct downstream.
     */
    private fun assertLoanIdentity(message: LendingOutboxMessage, loanId: java.util.UUID) {
        assertThat(fieldOf(message, "aggregateType")).isEqualTo("LOAN")
        assertThat(fieldOf(message, "aggregateId")).isEqualTo(loanId.toString())
        val party = fieldOf(message, "partyId")
        if (party != null) {
            assertThat(fieldOf(message, "aggregateId")).isNotEqualTo(party)
        }
    }

    @Test
    fun `loan disbursed carries sourceService on the wire`() {
        val app = proposedApplication().copy(status = OriginationState.READY_TO_DISBURSE, decidedBy = "bob")
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { applications.findById(app.id) } returns Uni.createFrom().item(app)
        every { loans.save(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        stubClaim()
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)
        stubBorrowerCreditSucceeds()

        val loan = service.disburse(app.id, "dave").await().indefinitely()

        val disbursed = emitted.single { it.eventType == "loan.disbursed" }
        assertThat(sourceServiceOf(disbursed)).isEqualTo("lending")
        assertThat(disbursed.payload).contains("\"sourceService\":\"lending\"")
        // The id comes from the returned aggregate, never from the payload under test.
        assertLoanIdentity(disbursed, loan.id.value)
        assertThat(fieldOf(disbursed, "partyId")).isEqualTo(app.partyId.toString())
    }

    @Test
    fun `loan interest_accrued carries sourceService on the wire`() {
        val loanId = LoanId.random()
        val due = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { installments.findAccruable(any(), any()) } returns Uni.createFrom().item(due)
        every { installments.markAccrued(any(), any()) } returns Uni.createFrom().item(1)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.accrueDueInterest(LocalDate.parse("2026-08-01"), 500).await().indefinitely()

        assertLoanIdentity(emitted.single { it.eventType == "loan.interest_accrued" }, loanId.value)
        assertThat(sourceServiceOf(emitted.single { it.eventType == "loan.interest_accrued" }))
            .isEqualTo("lending")
    }

    @Test
    fun `loan written_off carries sourceService on the wire`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findById(loanId) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { loans.update(any()) } answers { Uni.createFrom().item(firstArg<Loan>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.writeOff(loanId, WriteOffRequest(writtenOffBy = "carol", reason = "insolvency"))
            .await().indefinitely()

        val writtenOff = emitted.single { it.eventType == "loan.written_off" }
        assertThat(sourceServiceOf(writtenOff)).isEqualTo("lending")
        assertLoanIdentity(writtenOff, loanId.value)
    }

    @Test
    fun `loan rescheduled carries sourceService on the wire`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = twoInstallmentSchedule(loanId)
        mockRescheduleHappyPath(loanId, loan, schedule)
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { installments.saveAll(any()) } answers { Uni.createFrom().item(firstArg<List<LoanInstallment>>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.reschedule(loanId, rescheduleRequest(), "carol").await().indefinitely()

        val rescheduled = emitted.single { it.eventType == "loan.rescheduled" }
        assertThat(sourceServiceOf(rescheduled)).isEqualTo("lending")
        assertLoanIdentity(rescheduled, loanId.value)
    }

    @Test
    fun `loan stage_changed and loan provisioned carry sourceService on the wire`() {
        val loanId = LoanId.random()
        val loan = activeLoan(loanId)
        val schedule = listOf(
            LoanInstallment(
                loanId = loanId,
                number = 1,
                dueDate = firstDue,
                openingBalance = eur("12000.00"),
                principal = eur("946.19"),
                interest = eur("120.00"),
                payment = eur("1066.19"),
                closingBalance = eur("11053.81"),
            ),
        )
        val asOf = firstDue.plusDays(40)
        val prior = LoanProvisioningRecord(
            loanId = loanId,
            period = "2026-06",
            asOf = firstDue,
            outstandingBalance = eur("12000.00"),
            daysPastDue = 0,
            bucket = com.openbank.libs.lending.DelinquencyBucket.CURRENT,
            stage = Ifrs9Stage.STAGE_1,
            expectedCreditLoss = eur("108.00"),
            createdAt = fixedNow,
            modelVersion = "test-model-v1",
        )
        val emitted = mutableListOf<LendingOutboxMessage>()
        every { loans.findUnprovisioned(any(), any()) } returns Uni.createFrom().item(listOf(loan))
        every { loans.findById(loan.id) } returns Uni.createFrom().item(loan)
        every { installments.findByLoan(loanId) } returns Uni.createFrom().item(schedule)
        mockRiskParameters(loan, "0.02")
        every { provisioning.findByLoanAndPeriod(loanId, "2026-08") } returns Uni.createFrom().nullItem()
        every { provisioning.findLatestByLoan(loanId) } returns Uni.createFrom().item(prior)
        every { ledger.post(any()) } returns Uni.createFrom().item(Unit)
        every { provisioning.save(any()) } answers { Uni.createFrom().item(firstArg<LoanProvisioningRecord>()) }
        every { events.emit(capture(emitted)) } returns Uni.createFrom().item(Unit)

        service.runProvisioningCycle("2026-08", asOf, 500).await().indefinitely()

        val stage = emitted.single { it.eventType == "loan.stage_changed" }
        val provisioned = preparedProvisionedEvidence(emitted)
        assertThat(sourceServiceOf(stage)).isEqualTo("lending")
        assertThat(sourceServiceOf(provisioned)).isEqualTo("lending")
        assertLoanIdentity(stage, loanId.value)
        assertLoanIdentity(provisioned, loanId.value)
        // `loan.provisioned` carried no party at all before #8893, so an ECL history in the
        // warehouse could not be attributed to a borrower.
        assertThat(fieldOf(provisioned, "partyId")).isEqualTo(loan.partyId.toString())
    }

    /** Evidence is queued inside the command and becomes publishable only after ledger acknowledgement. */
    private fun preparedProvisionedEvidence(messages: List<LendingOutboxMessage>): LendingOutboxMessage {
        val command = messages.single { it.eventType == "lending.allowance.posting" }
        val payload = com.fasterxml.jackson.databind.ObjectMapper().readTree(command.payload)["eventPayload"].asText()
        return command.copy(eventType = "loan.provisioned", payload = payload)
    }
}
