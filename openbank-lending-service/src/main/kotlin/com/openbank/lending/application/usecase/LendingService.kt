// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.`in`.AccrueInterestUseCase
import com.openbank.lending.application.port.`in`.ApplyForLoanUseCase
import com.openbank.lending.application.port.`in`.CollateralUseCase
import com.openbank.lending.application.port.`in`.DisburseLoanUseCase
import com.openbank.lending.application.port.`in`.ProvisioningUseCase
import com.openbank.lending.application.port.`in`.RescheduleLoanUseCase
import com.openbank.lending.application.port.`in`.RunProvisioningCycleUseCase
import com.openbank.lending.application.port.`in`.ServicingUseCase
import com.openbank.lending.application.port.`in`.WriteOffLoanUseCase
import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.CatalogFosLoanPort
import com.openbank.lending.application.port.out.CatalogLoanProfile
import com.openbank.lending.application.port.out.CatalogLoanProfilePort
import com.openbank.lending.application.port.out.CollateralRepository
import com.openbank.lending.application.port.out.CollateralValuationPort
import com.openbank.lending.application.port.out.FosAction
import com.openbank.lending.application.port.out.FosCash
import com.openbank.lending.application.port.out.FosCommand
import com.openbank.lending.application.port.out.FosCommitmentRefused
import com.openbank.lending.application.port.out.FosLoanOperations
import com.openbank.lending.application.port.out.FosOperation
import com.openbank.lending.application.port.out.FosRoutePin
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
import com.openbank.lending.application.port.out.SignatureIntent
import com.openbank.lending.application.port.out.SignatureIntents
import com.openbank.lending.application.port.out.TimerArmingOutcome
import com.openbank.lending.domain.model.AccrualOutcome
import com.openbank.lending.domain.model.ApplicationStateSummary
import com.openbank.lending.domain.model.CatalogLoanSnapshot
import com.openbank.lending.domain.model.Collateral
import com.openbank.lending.domain.model.CollateralDecisionRequest
import com.openbank.lending.domain.model.CollateralRequest
import com.openbank.lending.domain.model.CollateralStatus
import com.openbank.lending.domain.model.DecisionRequest
import com.openbank.lending.domain.model.ForbearanceMeasure
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanApplication
import com.openbank.lending.domain.model.LoanApplicationRequest
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanProvisioningRecord
import com.openbank.lending.domain.model.LoanRateType
import com.openbank.lending.domain.model.LoanStateSummary
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.ProvisioningRunOutcome
import com.openbank.lending.domain.model.ProvisioningSnapshot
import com.openbank.lending.domain.model.RescheduleRequest
import com.openbank.lending.domain.model.SignApplicationRequest
import com.openbank.lending.domain.model.SubmitDocumentsRequest
import com.openbank.lending.domain.model.WithdrawApplicationRequest
import com.openbank.lending.domain.model.WriteOffRequest
import com.openbank.lending.infrastructure.compliance.OriginationConfig
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.CollateralId
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.Amortization
import com.openbank.libs.lending.Delinquency
import com.openbank.libs.lending.EclInputs
import com.openbank.libs.lending.Ifrs9
import com.openbank.libs.lending.Ifrs9Stage
import com.openbank.libs.lending.compliance.CompliancePackEvaluator
import com.openbank.libs.lending.origination.FourEyesDecision
import com.openbank.libs.lending.origination.OriginationActorKind
import com.openbank.libs.lending.origination.OriginationAdvance
import com.openbank.libs.lending.origination.OriginationState
import com.openbank.libs.lending.origination.OriginationStateMachine
import com.openbank.libs.lending.origination.OriginationTransition
import com.openbank.libs.lending.origination.OriginationTransitionResult
import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.PassportMode
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import io.quarkus.runtime.LaunchMode
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The lending bounded-context application service (ADR-0028). Orchestrates the pure `openbank-libs`
 * primitives (`Amortization`, `Ifrs9`, `Delinquency`) over persisted state, emits ledger postings
 * through the outbox, and enforces the four-eyes credit-decision rule server-side. No credit math
 * lives here — it is all in libs.
 */
private const val MAX_PROVISIONING_BATCH = 10_000
private val CLOSED_EXPOSURE_STATES = setOf(
    LoanStatus.CLOSED,
    LoanStatus.WRITTEN_OFF,
    LoanStatus.UNWOUND,
    LoanStatus.SETTLED,
)

@ApplicationScoped
// TooManyFunctions: this is the single application service for the whole bounded context
// (ADR-0028), implementing eight cohesive inbound-port interfaces — splitting it would scatter
// one aggregate's orchestration across files for no behavioral benefit.
// LargeClass: the accrued-interest work (#1245) pushed it over the budget. Suppressed rather than
// split in a money-path fix whose point is to be reviewable — an extraction here would bury the
// three-line economic change in a file move. The same call CustomerEdgeResource made. Splitting the
// servicing/provisioning loops out is a real follow-up, not a drive-by.
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class LendingService @Inject constructor(
    private val applications: LoanApplicationRepository,
    private val loans: LoanRepository,
    private val installments: InstallmentRepository,
    private val collateral: CollateralRepository,
    private val ledger: LedgerPostingPort,
    private val valuation: CollateralValuationPort,
    private val riskParameters: RiskParameterSource,
    private val events: LoanEventEmitter,
    private val clock: Clock,
    private val provisioning: ProvisioningRepository,
    private val complianceGuard: com.openbank.lending.infrastructure.compliance.CompliancePackGuard,
    private val originationConfig: OriginationConfig,
    private val workflowPort: com.openbank.lending.application.port.out.OriginationWorkflowPort,
    private val decisionEngine: OriginationDecisionService,
    private val borrowerAccounts: com.openbank.lending.application.port.out.BorrowerAccountLookupPort,
    private val borrowerCredit: com.openbank.lending.application.port.out.BorrowerCreditPort,
    private val catalogLoanProfiles: CatalogLoanProfilePort = UnusedCatalogLoanProfilePort,
) : ApplyForLoanUseCase,
    DisburseLoanUseCase,
    ServicingUseCase,
    AccrueInterestUseCase,
    WriteOffLoanUseCase,
    RescheduleLoanUseCase,
    CollateralUseCase,
    ProvisioningUseCase,
    RunProvisioningCycleUseCase {

    @Inject
    lateinit var accrualProgress: com.openbank.lending.application.port.out.AccrualProgressPort

    @Inject
    lateinit var forbearance: com.openbank.lending.application.port.out.ForbearanceMeasureRepository

    @Inject
    lateinit var signatureIntents: SignatureIntents

    @Inject
    lateinit var fosOperations: FosLoanOperations

    @Inject
    lateinit var fosCatalogue: CatalogFosLoanPort

    private val log = Logger.getLogger(LendingService::class.java)

    private val machine = OriginationStateMachine()

    private fun transition(application: LoanApplication, from: OriginationState, to: OriginationState, actor: String) =
        OriginationTransition(
            applicationId = application.id.value.toString(),
            from = from,
            to = to,
            actor = actor,
            actorKind = OriginationActorKind.HUMAN,
            reason = "origination transition $from -> $to",
            occurredAt = clock.instant(),
            packVersion = application.packVersion?.toString(),
        )

    private fun evaluateAndAdvance(
        existing: LoanApplication,
        next: OriginationState,
        actor: String,
    ): Uni<LoanApplication> = decisionEngine.evaluate(existing).flatMap { outcome ->
        val target = if (outcome.declined) OriginationState.DECLINED else next
        when (val result = machine.apply(transition(outcome.recorded, existing.status, target, actor))) {
            is OriginationTransitionResult.Rejected ->
                Uni.createFrom().failure(IllegalStateException(result.reason))
            is OriginationTransitionResult.Applied ->
                claimDecision(existing.status, outcome.recorded.copy(status = result.newState))
                    .signalWorkflow()
                    .call { _ -> events.emit(outcome.evidence) }
        }
    }

    private fun mandatoryStepsFor(application: LoanApplication): Set<OriginationState> =
        complianceGuard.resolveOriginationPack(application.jurisdiction, application.productType)
            ?.let { CompliancePackEvaluator.mandatorySteps(it) }
            ?: emptySet()

    private fun reflectionDaysFor(application: LoanApplication): Int? =
        complianceGuard.resolveOriginationPack(application.jurisdiction, application.productType)
            ?.pack?.reflectionPeriodDays

    /**
     * Claim an origination transition, or refuse.
     *
     * Every caller here has decided [updated] from a snapshot read in an earlier transaction, so it
     * must not write blindly: the row may have moved on since. The conditional UPDATE re-tests the
     * state the decision was taken against, and `0` rows claimed means someone else got there first
     * — the same `IllegalStateException` the caller would have received a moment later, which the
     * resource already maps (422 on advance, 409 on decide). Nothing downstream of a refusal runs:
     * no evidence event, no workflow signal (issue #3850).
     *
     * On success the claimed application is returned from memory.
     *
     * This overload writes status and the three HUMAN decision fields only. The ASSESSMENT leg's
     * engine outputs go through [claimDecision], which writes them in the same statement — see the
     * note there for why they were previously computed and thrown away.
     */
    private fun claimTransition(from: OriginationState, updated: LoanApplication): Uni<LoanApplication> =
        applications.compareAndSetStatus(
            updated.id,
            from,
            updated.status,
            updated.decidedBy,
            updated.decisionReason,
            updated.decidedAt,
        ).flatMap { claimed ->
            if (claimed == 0) {
                Uni.createFrom().failure(
                    IllegalStateException(
                        "Concurrent modification: application ${updated.id} is no longer in $from",
                    ),
                )
            } else {
                Uni.createFrom().item(updated)
            }
        }

    /**
     * The ASSESSMENT claim: the transition AND the ADR-0213 evidence, in one conditional statement.
     *
     * Until this existed the engine's outputs were computed, returned in the response and emitted as
     * a `credit.decision.evaluated` event — and never stored, because the claim wrote only status and
     * the three human decision fields. So `decision_outcome` was NULL on every row the engine had
     * decided, and anything reading the application back (the credit-risk console, a per-loan
     * reconstruction) saw an application with no decision on it. The columns had been there since
     * `V11__decision_engine_inputs.sql`. Measured by `CreditRiskConsoleIT`, which drives a real
     * application through ASSESSMENT and then reads it back over HTTP: before this change the read
     * returned an empty list.
     *
     * Writing them in the SAME statement as the transition is deliberate — two statements could leave
     * a row in DECISION_PENDING with no decision behind it.
     */
    private fun claimDecision(from: OriginationState, updated: LoanApplication): Uni<LoanApplication> =
        applications.compareAndSetDecision(updated, from).flatMap { claimed ->
            if (claimed == 0) {
                Uni.createFrom().failure(
                    IllegalStateException(
                        "Concurrent modification: application ${updated.id} is no longer in $from",
                    ),
                )
            } else {
                Uni.createFrom().item(updated)
            }
        }

    private fun Uni<LoanApplication>.signalWorkflow(): Uni<LoanApplication> =
        call { app -> armTimers(app.id, app.status, reflectionDaysFor(app)) }

    /**
     * Reports a state entry to the durable-timer backend and **reads the answer** (#6085).
     *
     * The port used to return `Uni<Unit>` from both implementations, so the offline no-op's
     * discard was indistinguishable from the Temporal adapter's success and no call site could
     * have noticed. [TimerArmingOutcome] gives the two outcomes different values; this is the
     * consumer that acts on the difference. A field nothing reads is a latent trap, not a control.
     *
     * It deliberately does not fail the chain: arming a timer accompanies the transition, it is
     * not the transition, and refusing here would take the whole origination path down in an
     * offline build (ADR-0028 D3). Making a *shipped* image reach this branch is what
     * `LendingAdapterBindingVerifier` prevents, at boot, before any application exists.
     */
    private fun armTimers(
        applicationId: LoanApplicationId,
        state: OriginationState,
        reflectionPeriodDays: Int?,
    ): Uni<TimerArmingOutcome> =
        workflowPort.stateEntered(applicationId, state, reflectionPeriodDays).invoke { outcome ->
            if (outcome != TimerArmingOutcome.ARMED) {
                log.warnf(
                    "application %s entered %s with NO durable timer armed (%s): the document-SLA, " +
                        "offer-expiry and reflection-period waits are unenforced for it.",
                    applicationId.value,
                    state,
                    outcome,
                )
            }
        }

    private fun Uni<LoanApplication>.emitEvidence(
        from: String,
        actor: String,
        actorKind: OriginationActorKind,
        reason: String,
    ): Uni<LoanApplication> = call { app ->
        events.emit(transitionEvidence(app, from, app.status, actor, actorKind, reason))
    }

    /**
     * Refused-command evidence: a control that said no is as much a part of the record as one that
     * said yes. A separate event type from `credit.application.transition`, because nothing moved —
     * a reader rebuilding the lifecycle from transitions must not see a step that did not happen.
     * Same PII-minimised envelope: identifiers and codes, never application data.
     */
    private fun refusalEvidence(
        application: LoanApplication,
        attempted: String,
        actor: String,
        refusal: OriginationRefusedException,
    ): LendingOutboxMessage {
        val id = application.id.value
        // Serialised, not concatenated: actorId is a principal name, and every field must be escaped.
        val payload = REFUSAL_JSON.writeValueAsString(
            linkedMapOf(
                "eventType" to REFUSED_EVENT_TYPE,
                "aggregateType" to "LOAN_APPLICATION",
                "aggregateId" to id.toString(),
                "loanApplicationId" to id.toString(),
                "partyId" to application.partyId.toString(),
                "state" to application.status.name,
                "attemptedAction" to attempted,
                "outcome" to "REFUSED",
                "code" to refusal.code,
                "actorId" to actor,
                "actorKind" to OriginationActorKind.HUMAN.name,
                "packVersion" to application.packVersion,
                "occurredAt" to clock.instant().toString(),
                "correlationId" to id.toString(),
                "sourceService" to "lending",
            ),
        )
        return LendingOutboxMessage(aggregateId = id, eventType = REFUSED_EVENT_TYPE, payload = payload)
    }

    /**
     * Record the refusal durably, then fail with it. The evidence write is its own outbox commit (the
     * refused command has no transaction to join). If that write itself fails the command is STILL
     * refused — failing open to keep an audit line would invert the control — and the loss is logged.
     */
    private fun <T> refuse(
        application: LoanApplication,
        attempted: String,
        actor: String,
        refusal: OriginationRefusedException,
    ): Uni<T> = events.emit(refusalEvidence(application, attempted, actor, refusal))
        .onFailure().invoke { e ->
            // Persistence exceptions can include rejected payload values; keep them out of logs.
            log.errorf(
                "refusal evidence NOT recorded for application %s (%s), cause=%s",
                application.id.value,
                refusal.code,
                e.javaClass.simpleName,
            )
        }
        .onItemOrFailure().transformToUni { _, _ -> Uni.createFrom().failure<T>(refusal) }

    /** An application past the decision point must name its decider; one that does not was never decided. */
    private fun lacksDecision(application: LoanApplication): Boolean =
        OriginationAdvance.requiresRecordedDecision(application.status) && application.decidedBy.isNullOrBlank()

    private fun decisionMissing(application: LoanApplication) = OriginationRefusedException(
        OriginationRefusedException.DECISION_MISSING,
        "No recorded four-eyes decision on an application in ${application.status}; it cannot proceed",
    )

    /**
     * Canonical credit evidence event (ADR-0214 D1/D2) for the transactional outbox. Callers
     * requiring an atomic transition emit inside the application transaction. The envelope carries
     * identifiers, versions and hashes rather than application data. correlationId == applicationId, so
     * the audit chain reconstructs the whole lifecycle from one key.
     */
    private fun transitionEvidence(
        application: LoanApplication,
        from: String,
        to: OriginationState,
        actor: String,
        actorKind: OriginationActorKind,
        reason: String,
    ): LendingOutboxMessage {
        val id = application.id.value
        val signedAt = application.signatureRecordedAt?.takeIf { to == OriginationState.SIGNED }
        val occurredAt = signedAt?.toInstant() ?: clock.instant()
        val payload = buildString {
            append("""{"eventType":"credit.application.transition",""")
            append(""""aggregateType":"LOAN_APPLICATION",""")
            append(""""aggregateId":"$id",""")
            append(""""loanApplicationId":"$id",""")
            append(""""partyId":"${application.partyId}",""")
            append(""""fromState":"$from",""")
            append(""""toState":"${to.name}",""")
            append(""""actorId":"$actor",""")
            append(""""actorKind":"${actorKind.name}",""")
            append(""""reason":"${reason.replace("\"", "'")}",""")
            append(""""packVersion":${application.packVersion ?: "null"},""")
            append(""""occurredAt":"$occurredAt",""")
            append(""""correlationId":"$id",""")
            append(""""sourceService":"lending"}""")
        }
        return LendingOutboxMessage(
            aggregateId = id,
            eventType = "credit.application.transition",
            payload = payload,
        )
    }

    // --- Origination --------------------------------------------------------------------------------

    override fun apply(request: LoanApplicationRequest, proposedBy: String): Uni<LoanApplication> {
        require(request.passportMode == null || request.passportGrantId != null) { "Passport mode requires a grant" }
        require(request.passportGrantId == null || request.catalogOfferingId != null) {
            "Passport origination requires a published catalogue offering"
        }
        return request.catalogOfferingId?.let { offeringId ->
            catalogLoanProfiles.resolvePublished(offeringId).flatMap { profile ->
                applyCatalogProfile(request, proposedBy, profile)
            }
        } ?: applyLegacy(request, proposedBy, null)
    }

    private fun applyCatalogProfile(
        request: LoanApplicationRequest,
        proposedBy: String,
        profile: CatalogLoanProfile,
    ): Uni<LoanApplication> {
        val priced = priceCatalogRequest(request, profile)
        val grant = request.passportGrantId
        if (grant != null) {
            val mode = request.passportMode ?: PassportMode.FOS
            requireCommitmentMode(mode)
            return fosCatalogue.resolve(grant, request.partyId, profile.snapshot, mode).flatMap { route ->
                check(route.mode == mode) { "Catalogue returned a different passport mode" }
                val host = MarketCountry(route.hostCountry)
                require(host != DOMESTIC_MARKET && profile.markets?.includes(host) == true) {
                    "Catalogue offering does not include the passport host market"
                }
                require(request.jurisdiction == null || request.jurisdiction == host.code) {
                    "Requested jurisdiction does not match the approved passport route"
                }
                require(profile.productType == "INSTALLMENT_LOAN" && route.customerSegment == "RETAIL") {
                    "The passport route requires a retail installment product"
                }
                require(request.productType == null || request.productType == "CONSUMER_CREDIT") {
                    "Requested credit type does not match the passport offering"
                }
                val routed = priced.copy(jurisdiction = host.code, productType = "CONSUMER_CREDIT")
                applyLegacy(routed, proposedBy, profile.snapshot, FosRoutePin(grant, route))
            }
        }
        val markets = profile.markets
        if (markets != null) {
            require(markets.includes(DOMESTIC_MARKET)) { "Catalog offering is outside the Czech domestic route" }
            require(request.jurisdiction == null || request.jurisdiction == DOMESTIC_MARKET.code) {
                "Catalog offering requires the Czech domestic jurisdiction"
            }
        }
        val domestic = priced.copy(jurisdiction = if (markets == null) request.jurisdiction else DOMESTIC_MARKET.code)
        return applyLegacy(domestic, proposedBy, profile.snapshot)
    }

    private fun priceCatalogRequest(
        request: LoanApplicationRequest,
        profile: CatalogLoanProfile,
    ): LoanApplicationRequest {
        require(request.requestedAmount.currency.code == profile.currency) {
            "Requested currency does not match catalog"
        }
        require(request.termPeriods == profile.tenorMonths) { "Requested term does not match catalog" }
        require(request.periodsPerYear == MONTHS_PER_YEAR) { "Catalog loans require monthly periods" }
        require(request.method == profile.method) { "Requested amortization method does not match catalog" }
        require(profile.minPrincipal == null || request.requestedAmount.amount >= profile.minPrincipal) {
            "Requested amount is below the catalog minimum"
        }
        require(profile.maxPrincipal == null || request.requestedAmount.amount <= profile.maxPrincipal) {
            "Requested amount exceeds the catalog maximum"
        }
        // A catalog profile publishes a single rate and no index terms, so a catalog loan is FIXED.
        require(request.rateTerms.rateType == LoanRateType.FIXED) { "Catalog loans carry a FIXED rate" }
        return request.copy(nominalAnnualRate = profile.nominalAnnualRate)
    }

    private fun applyLegacy(
        request: LoanApplicationRequest,
        proposedBy: String,
        catalogSnapshot: CatalogLoanSnapshot?,
        fosRoute: FosRoutePin? = null,
    ): Uni<LoanApplication> {
        complianceGuard.checkOriginationAllowed(request.jurisdiction, request.productType)
        require(request.requestedAmount.isPositive()) { "Requested amount must be positive" }
        require(request.termPeriods > 0) { "Term must be at least one period" }
        require(request.nominalAnnualRate.signum() >= 0) { "Nominal rate cannot be negative" }
        request.rateTerms.validate(request.firstDueDate)
        require(request.rateTerms.rateType == LoanRateType.FIXED || originationConfig.floatingRateEnabled) {
            "FLOATING-rate origination is not enabled: no reset engine reprices a floating loan yet"
        }
        require(proposedBy.isNotBlank()) { "Proposer identity is required" }
        listOf(request.verifiedIncomeMonthly, request.existingDebtServiceMonthly, request.existingDebtOutstanding)
            .filterNotNull().forEach { value ->
                require(value.currency == request.requestedAmount.currency) { "Affordability currencies must match" }
                require(value.isNonNegative()) { "Affordability inputs cannot be negative" }
            }
        val now = OffsetDateTime.now(clock)
        val pack = complianceGuard.resolveOriginationPack(request.jurisdiction, request.productType)
        requireFosOriginationAllowed(fosRoute, pack != null)
        val application = LoanApplication(
            partyId = request.partyId,
            requestedAmount = request.requestedAmount,
            nominalAnnualRate = request.nominalAnnualRate,
            rateTerms = request.rateTerms,
            termPeriods = request.termPeriods,
            periodsPerYear = request.periodsPerYear,
            method = request.method,
            firstDueDate = request.firstDueDate,
            status = OriginationState.SUBMITTED,
            // Trusted: the authenticated maker, captured by the adapter from the JWT subject.
            proposedBy = proposedBy,
            createdAt = now,
            jurisdiction = request.jurisdiction,
            productType = request.productType,
            packVersion = pack?.pack?.version,
            verifiedIncomeMonthly = request.verifiedIncomeMonthly,
            existingDebtServiceMonthly = request.existingDebtServiceMonthly,
            existingDebtOutstanding = request.existingDebtOutstanding,
            ageYears = request.ageYears,
            residency = request.residency,
            employmentTenureMonths = request.employmentTenureMonths,
            catalogSnapshot = catalogSnapshot,
        )
        return saveApplication(application, fosRoute).call { saved ->
            val state = if (originationConfig.autoApprove) straightThrough(saved).status else saved.status
            armTimers(saved.id, state, reflectionDaysFor(saved))
        }.map { saved ->
            if (originationConfig.autoApprove) straightThrough(saved) else saved
        }.call { saved ->
            events.emit(
                transitionEvidence(
                    application.copy(status = saved.status),
                    "NONE",
                    saved.status,
                    if (originationConfig.autoApprove) OriginationConfig.SANDBOX_ACTOR else proposedBy,
                    OriginationActorKind.HUMAN,
                    "application submitted",
                ),
            )
        }
    }

    private fun requireCommitmentMode(mode: PassportMode) {
        // Until B2 supplies branch books, exercise this path only in the isolated integration runtime.
        require(mode != PassportMode.BRANCH || LaunchMode.current() == LaunchMode.TEST) {
            "Branch lending requires branch-aware booking"
        }
    }

    private fun requireFosOriginationAllowed(route: FosRoutePin?, hasHostPack: Boolean) {
        require(route == null || (hasHostPack && !originationConfig.autoApprove)) {
            "Passport lending requires an active host pack and human approval"
        }
    }

    private fun saveApplication(application: LoanApplication, route: FosRoutePin?): Uni<LoanApplication> =
        if (route == null) {
            applications.save(application)
        } else {
            applications.withLocked(application.id) {
                applications.save(application).call { saved -> fosOperations.pin(saved.id.value, route) }
            }
        }

    private data object UnusedCatalogLoanProfilePort : CatalogLoanProfilePort {
        override fun resolvePublished(offeringId: UUID): Uni<CatalogLoanProfile> =
            Uni.createFrom().failure(IllegalStateException("catalog loan profiles are not configured"))
    }

    /**
     * Sandbox straight-through drive (ADR-0211 D5, never in production): validate the full
     * forward path through the state machine, then persist the terminal STP state once.
     */
    private fun straightThrough(application: LoanApplication): LoanApplication {
        val mandatory = mandatoryStepsFor(application)
        var state = application.status
        while (state != OriginationState.READY_TO_DISBURSE) {
            // A decision state has no forward drive; the sandbox STP records an explicit approval by
            // its own actor instead, through the same four-eyes guard every human decision passes.
            val decision = OriginationAdvance.requiresDecision(state)
            val next = if (decision) OriginationState.OFFERED else OriginationAdvance.nextState(state, mandatory)
            if (next == null) return application.copy(status = state)
            val base = transition(application, state, next, OriginationConfig.SANDBOX_ACTOR)
            val result = machine.apply(
                if (decision) base.copy(metadata = FourEyesDecision.metadata(true, application.proposedBy)) else base,
            )
            check(result is OriginationTransitionResult.Applied) {
                "STP drive refused at $state -> $next: ${(result as OriginationTransitionResult.Rejected).reason}"
            }
            state = result.newState
        }
        return application.copy(status = state, decidedBy = OriginationConfig.SANDBOX_ACTOR)
    }

    override fun advance(id: LoanApplicationId, actor: String): Uni<LoanApplication> =
        applications.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
                actor.isBlank() ->
                    Uni.createFrom().failure(IllegalArgumentException("Actor identity is required"))
                // A decision state is left only through decide() by a second person. Refuse here,
                // before the state machine, so the caller gets a typed answer naming the right action.
                OriginationAdvance.requiresDecision(existing.status) ->
                    refuse(
                        existing,
                        "ADVANCE",
                        actor,
                        OriginationRefusedException(
                            OriginationRefusedException.DECISION_REQUIRED,
                            "Application is in ${existing.status} and awaits a four-eyes decision by someone other " +
                                "than the proposer; use POST /api/v1/lending/applications/{id}/decision instead of advance",
                        ),
                    )
                lacksDecision(existing) ->
                    refuse(existing, "ADVANCE", actor, decisionMissing(existing))
                else -> {
                    val next = OriginationAdvance.nextState(existing.status, mandatoryStepsFor(existing))
                    when {
                        next == null ->
                            Uni.createFrom().failure(
                                IllegalStateException("No forward transition from ${existing.status}"),
                            )
                        existing.status == OriginationState.ASSESSMENT ->
                            evaluateAndAdvance(existing, next, actor)
                        else -> when (
                            val result = machine.apply(transition(existing, existing.status, next, actor))
                        ) {
                            is OriginationTransitionResult.Rejected ->
                                Uni.createFrom().failure(IllegalStateException(result.reason))
                            is OriginationTransitionResult.Applied ->
                                claimTransition(existing.status, existing.copy(status = result.newState))
                                    .signalWorkflow()
                                    .emitEvidence(
                                        existing.status.name,
                                        actor,
                                        OriginationActorKind.HUMAN,
                                        "operator advance",
                                    )
                        }
                    }
                }
            }
        }

    override fun expireIfInState(id: LoanApplicationId, expectedState: String, actor: String): Uni<LoanApplication> =
        applications.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
                existing.status.name != expectedState ->
                    Uni.createFrom().item(existing)
                else -> when (
                    val result = machine.apply(
                        transition(existing, existing.status, OriginationState.EXPIRED, actor).copy(
                            actorKind = OriginationActorKind.SYSTEM,
                            reason = "durable timer elapsed in $expectedState (ADR-0211 D2)",
                        ),
                    )
                ) {
                    is OriginationTransitionResult.Rejected ->
                        Uni.createFrom().failure(IllegalStateException(result.reason))
                    is OriginationTransitionResult.Applied ->
                        claimTransition(existing.status, existing.copy(status = result.newState))
                            .signalWorkflow()
                            .emitEvidence(
                                existing.status.name,
                                actor,
                                OriginationActorKind.SYSTEM,
                                "durable timer elapsed",
                            )
                }
            }
        }

    override fun advanceIfInState(id: LoanApplicationId, expectedState: String, actor: String): Uni<LoanApplication> =
        applications.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
                existing.status.name != expectedState ->
                    Uni.createFrom().item(existing)
                else -> advance(id, actor)
            }
        }

    override fun decide(id: LoanApplicationId, decision: DecisionRequest, decidedBy: String): Uni<LoanApplication> =
        applications.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
                existing.status != OriginationState.FOUR_EYES ->
                    Uni.createFrom().failure(
                        IllegalStateException("Application is not awaiting a four-eyes decision: ${existing.status}"),
                    )
                decidedBy.isBlank() ->
                    Uni.createFrom().failure(IllegalArgumentException("Decider identity is required"))
                // Four-eyes: the decider must not be the proposer. Both identities are the authenticated
                // JWT subject (never client-supplied), so the separation cannot be spoofed (ADR-0028 D5).
                decidedBy == existing.proposedBy ->
                    refuse(
                        existing,
                        "DECIDE",
                        decidedBy,
                        OriginationRefusedException(
                            OriginationRefusedException.SEGREGATION_OF_DUTIES,
                            "Four-eyes violation: approver must differ from proposer",
                        ),
                    )
                else -> commitCheckerDecision(existing, decision, decidedBy).signalWorkflow()
            }
        }

    /** Serialize the checker transition and its evidence. Signal timers only after this commit. */
    private fun commitCheckerDecision(
        expected: LoanApplication,
        decision: DecisionRequest,
        decidedBy: String,
    ): Uni<LoanApplication> = applications.withLocked(expected.id) { current ->
        if (current == null || current.status != expected.status || current.proposedBy != expected.proposedBy) {
            return@withLocked Uni.createFrom().failure(
                IllegalStateException("Application changed before four-eyes decision"),
            )
        }
        val target = if (decision.approve) OriginationState.OFFERED else OriginationState.DECLINED
        val command = transition(current, current.status, target, decidedBy)
            .copy(metadata = FourEyesDecision.metadata(decision.approve, current.proposedBy))
        when (val result = machine.apply(command)) {
            is OriginationTransitionResult.Rejected -> Uni.createFrom().failure(IllegalStateException(result.reason))
            is OriginationTransitionResult.Applied -> claimTransition(
                current.status,
                current.copy(
                    status = result.newState,
                    decidedBy = decidedBy,
                    decisionReason = decision.reason,
                    decidedAt = OffsetDateTime.now(clock),
                ),
            ).emitEvidence(
                current.status.name,
                decidedBy,
                OriginationActorKind.HUMAN,
                decision.reason ?: "four-eyes decision",
            )
        }
    }

    // --- Explicit origination commands (ADR-0211 D1/D2) ---------------------------------------------

    /**
     * Pre-disbursement withdrawal. The policy graph is the authority on which states may still be
     * abandoned: every pre-SIGNED state carries a WITHDRAWN edge, SIGNED and later do not (a
     * signed contract unwinds through the ADR-0215 exit paths, not by deleting the application),
     * so the machine's refusal IS the state check — there is deliberately no duplicated
     * state-list here to drift out of sync with the graph.
     */
    override fun withdraw(
        id: LoanApplicationId,
        request: WithdrawApplicationRequest,
        withdrawnBy: String,
    ): Uni<LoanApplication> = applications.findById(id).flatMap { existing ->
        when {
            existing == null ->
                Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
            withdrawnBy.isBlank() ->
                Uni.createFrom().failure(IllegalArgumentException("Withdrawer identity is required"))
            else -> when (
                val result = machine.apply(
                    transition(existing, existing.status, OriginationState.WITHDRAWN, withdrawnBy)
                        .copy(reason = request.reason),
                )
            ) {
                is OriginationTransitionResult.Rejected ->
                    Uni.createFrom().failure(IllegalStateException(result.reason))
                is OriginationTransitionResult.Applied ->
                    claimTransition(existing.status, existing.copy(status = result.newState))
                        .signalWorkflow()
                        .emitEvidence(
                            existing.status.name,
                            withdrawnBy,
                            OriginationActorKind.HUMAN,
                            request.reason,
                        )
            }
        }
    }

    override fun submitDocuments(
        id: LoanApplicationId,
        request: SubmitDocumentsRequest,
        submittedBy: String,
    ): Uni<LoanApplication> = applications.findById(id).flatMap { existing ->
        when {
            existing == null ->
                Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
            existing.status != OriginationState.DOCS_REQUIRED ->
                Uni.createFrom().failure(
                    IllegalStateException("Application is not awaiting document submission: ${existing.status}"),
                )
            submittedBy.isBlank() ->
                Uni.createFrom().failure(IllegalArgumentException("Submitter identity is required"))
            else -> when (
                val result = machine.apply(
                    transition(existing, existing.status, OriginationState.ASSESSMENT, submittedBy)
                        .copy(reason = request.reason ?: "customer documents submitted"),
                )
            ) {
                is OriginationTransitionResult.Rejected ->
                    Uni.createFrom().failure(IllegalStateException(result.reason))
                is OriginationTransitionResult.Applied ->
                    claimTransition(existing.status, existing.copy(status = result.newState))
                        .signalWorkflow()
                        .emitEvidence(
                            existing.status.name,
                            submittedBy,
                            OriginationActorKind.HUMAN,
                            request.reason ?: "customer documents submitted",
                        )
            }
        }
    }

    override fun sign(id: LoanApplicationId, request: SignApplicationRequest, signedBy: String): Uni<LoanApplication> =
        applications.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
                existing.requiresFosPermit() -> signFos(existing, request, signedBy)
                existing.signatureRecordedAt != null && existing.supportsDurableSignature() ->
                    replaySignature(existing, request, signedBy)
                existing.status != OriginationState.AWAITING_SIGNATURE ->
                    Uni.createFrom().failure(
                        IllegalStateException("Application is not awaiting signature: ${existing.status}"),
                    )
                signedBy.isBlank() ->
                    Uni.createFrom().failure(IllegalArgumentException("Signer identity is required"))
                // Fail closed, same rule as disburse: a post-decision state reached without a
                // recorded decider was never decided and must not advance.
                lacksDecision(existing) ->
                    refuse(existing, "SIGN", signedBy, decisionMissing(existing))
                else -> when (
                    val result = machine.apply(
                        transition(existing, existing.status, OriginationState.SIGNED, signedBy)
                            .copy(reason = "customer signature received"),
                    )
                ) {
                    is OriginationTransitionResult.Rejected ->
                        Uni.createFrom().failure(IllegalStateException(result.reason))
                    is OriginationTransitionResult.Applied ->
                        if (existing.supportsDurableSignature()) {
                            stageSignature(existing, request, signedBy)
                        } else {
                            recordSignature(existing, result.newState, request, signedBy)
                        }
                }
            }
        }

    private fun LoanApplication.supportsDurableSignature(): Boolean =
        jurisdiction == DOMESTIC_MARKET.code && catalogSnapshot != null

    private fun LoanApplication.signatureIntent(request: SignApplicationRequest, actor: String): SignatureIntent {
        val pin = checkNotNull(catalogSnapshot)
        return SignatureIntent(
            Ids.newId(),
            id,
            pin.revisionId,
            pin.contentHash,
            request.artefactHash,
            actor,
            SyntheticTaintKafkaRail.currentlyTainted(),
        )
    }

    private fun stageSignature(
        existing: LoanApplication,
        request: SignApplicationRequest,
        actor: String,
    ): Uni<LoanApplication> = applications.withLocked(existing.id) { locked ->
        val current = locked ?: throw signatureClaimLost(existing)
        if (current.status != existing.status && current.signatureRecordedAt == null) {
            throw signatureClaimLost(existing)
        }
        if (lacksDecision(current)) throw decisionMissing(current)
        val candidate = current.signatureIntent(request, actor)
        val stored = if (current.signatureRecordedAt == null) {
            signatureIntents.stage(candidate).map<SignatureIntent?> { it }
        } else {
            signatureIntents.find(current.id)
        }
        stored.map { intent ->
            check(intent != null && intent.matches(candidate)) { "A different signature request is already recorded" }
            intent
        }
    }.flatMap(::finishSignatureIntent)

    private fun replaySignature(
        application: LoanApplication,
        request: SignApplicationRequest,
        actor: String,
    ): Uni<LoanApplication> = signatureIntents.find(application.id).map { stored ->
        check(
            stored != null &&
                application.signatureArtefactHash == stored.artefactHash &&
                stored.matches(application.signatureIntent(request, actor)),
        ) {
            "The signature request does not match the recorded operation"
        }
        application
    }

    fun finishSignatureIntent(intent: SignatureIntent): Uni<LoanApplication> =
        applications.withLocked(intent.applicationId) { current ->
            checkNotNull(current) { "Signature application no longer exists" }
            val pin = current.catalogSnapshot
            check(
                current.supportsDurableSignature() &&
                    pin != null &&
                    pin.revisionId == intent.revisionId &&
                    pin.contentHash == intent.revisionContentHash,
            ) { "Signature product revision changed" }
            if (current.signatureRecordedAt != null) {
                check(current.signatureArtefactHash == intent.artefactHash) { "Signature artefact changed" }
                Uni.createFrom().item(current to false)
            } else {
                check(current.status == OriginationState.AWAITING_SIGNATURE) {
                    "Application is no longer awaiting signature"
                }
                if (lacksDecision(current)) throw decisionMissing(current)
                commitSignature(current, OriginationState.SIGNED, intent.artefactHash, intent.actor)
                    .call { _ -> signatureIntents.complete(intent.id) }
                    .map { it to true }
            }
        }.call { (application, changed) ->
            if (changed) {
                armTimers(application.id, application.status, reflectionDaysFor(application))
            } else {
                Uni.createFrom().nullItem<TimerArmingOutcome>()
            }
        }.map { it.first }

    private fun recordSignature(
        existing: LoanApplication,
        state: OriginationState,
        request: SignApplicationRequest,
        signedBy: String,
    ): Uni<LoanApplication> = applications.withLocked(existing.id) { locked ->
        val current = locked ?: throw signatureClaimLost(existing)
        if (current.status != existing.status) throw signatureClaimLost(existing)
        if (lacksDecision(current)) throw decisionMissing(current)
        commitSignature(current, state, request.artefactHash, signedBy)
    }.signalWorkflow()

    private fun commitSignature(
        current: LoanApplication,
        state: OriginationState,
        artefactHash: String,
        signedBy: String,
    ): Uni<LoanApplication> {
        val signed = current.copy(
            status = state,
            signatureArtefactHash = artefactHash,
            signatureRecordedAt = OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS),
        )
        return applications.compareAndSetSignature(signed, current.status).map { claimed ->
            if (claimed == 0) throw signatureClaimLost(current)
            signed
        }.emitEvidence(
            current.status.name,
            signedBy,
            OriginationActorKind.HUMAN,
            "customer signature received (artefact $artefactHash)",
        )
    }

    private fun signatureClaimLost(existing: LoanApplication) = IllegalStateException(
        "Concurrent modification: application ${existing.id} is no longer in ${existing.status}",
    )

    override fun escalateFourEyesSlaIfPending(id: LoanApplicationId, actor: String): Uni<Boolean> =
        applications.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $id"))
                // A decision already moved the row on: nothing to escalate. Returning false (not
                // failing) is what makes the activity idempotent — a duplicated fire after a
                // Temporal retry observes the decided state and reports "no escalation needed".
                existing.status != OriginationState.FOUR_EYES -> Uni.createFrom().item(false)
                else -> events.emit(fourEyesEscalationEvidence(existing, actor)).map { true }
            }
        }

    /**
     * The escalation's evidence record (ADR-0214): same PII-minimised envelope as a transition,
     * own event type — an escalation moved nothing, and a lifecycle reader must not see it as a
     * step. Serialised with Jackson (not string-built) because the payload carries no caller
     * strings beyond the fixed machine actor, and the refusal envelope already proves this shape.
     */
    private fun fourEyesEscalationEvidence(application: LoanApplication, actor: String): LendingOutboxMessage {
        val id = application.id.value
        val payload = REFUSAL_JSON.writeValueAsString(
            linkedMapOf(
                "eventType" to FOUR_EYES_ESCALATION_EVENT_TYPE,
                "aggregateType" to "LOAN_APPLICATION",
                "aggregateId" to id.toString(),
                "loanApplicationId" to id.toString(),
                "partyId" to application.partyId.toString(),
                "state" to application.status.name,
                "actorId" to actor,
                "actorKind" to OriginationActorKind.SYSTEM.name,
                "reason" to "four-eyes SLA elapsed without a decision (ADR-0211 D2); no auto-approval",
                "packVersion" to application.packVersion,
                "occurredAt" to clock.instant().toString(),
                "correlationId" to id.toString(),
                "sourceService" to "lending",
            ),
        )
        return LendingOutboxMessage(
            aggregateId = id,
            eventType = FOUR_EYES_ESCALATION_EVENT_TYPE,
            payload = payload,
        )
    }

    override fun getApplication(id: LoanApplicationId): Uni<LoanApplication?> = applications.findById(id)

    override fun listApplications(partyId: UUID): Uni<List<LoanApplication>> = applications.findByParty(partyId)

    override fun listApplications(partyId: UUID, limit: Int): Uni<List<LoanApplication>> =
        applications.findByParty(partyId, limit)

    override fun listRecentApplications(status: String?, limit: Int): Uni<List<LoanApplication>> =
        applications.findRecent(status, limit.coerceIn(1, MAX_LIST_LIMIT))

    // Deliberately UNCAPPED: the point of a summary is that it is not a page. The result set is
    // bounded by the number of (state, currency) pairs, not by the size of the book.
    override fun summariseApplications(): Uni<List<ApplicationStateSummary>> = applications.summariseByState()

    override fun summariseLoans(): Uni<List<LoanStateSummary>> = loans.summariseByState()

    // --- Disbursement (origination → servicing) -----------------------------------------------------

    override fun disburse(applicationId: LoanApplicationId, disbursedBy: String): Uni<Loan> =
        applications.findById(applicationId).flatMap { application ->
            when {
                application == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Application not found: $applicationId"))
                application.requiresFosPermit() -> disburseFos(application, disbursedBy)
                application.status != OriginationState.READY_TO_DISBURSE ->
                    Uni.createFrom().failure(
                        IllegalStateException(
                            "Only a READY_TO_DISBURSE application can be disbursed: ${application.status}",
                        ),
                    )
                disbursedBy.isBlank() ->
                    Uni.createFrom().failure(IllegalArgumentException("Disburser identity is required"))
                // Fail closed: a disbursable application must carry the four-eyes decision that made it so.
                // A null decider would make the approver comparison below vacuous.
                lacksDecision(application) ->
                    refuse(application, "DISBURSE", disbursedBy, decisionMissing(application))
                // Segregation of duties: the officer releasing cash must be neither the one who proposed
                // the loan nor the one who approved it (EBA/GL/2020/06). Identities are trusted JWT subjects.
                disbursedBy == application.decidedBy || disbursedBy == application.proposedBy ->
                    refuse(
                        application,
                        "DISBURSE",
                        disbursedBy,
                        OriginationRefusedException(
                            OriginationRefusedException.SEGREGATION_OF_DUTIES,
                            "Segregation of duties: disburser must differ from the proposer and the approver",
                        ),
                    )
                else -> bookLoan(application, disbursedBy)
            }
        }

    /** The local half of a booking; every call joins the caller's locked transaction (#11626). */
    private fun bookLocally(
        loan: Loan,
        rows: List<LoanInstallment>,
        application: LoanApplication,
        disbursedBy: String,
    ): Uni<Loan> = loans.save(loan)
        .flatMap { saved -> installments.saveAll(rows).map { saved } }
        .flatMap { saved ->
            when (
                val st = machine.apply(
                    transition(application, application.status, OriginationState.DISBURSED, disbursedBy),
                )
            ) {
                is OriginationTransitionResult.Rejected ->
                    Uni.createFrom().failure(IllegalStateException(st.reason))
                is OriginationTransitionResult.Applied ->
                    // Still a claim, not a blind write, even under the lock: the predicate is the
                    // second line of defence and costs nothing.
                    claimTransition(application.status, application.copy(status = st.newState))
                        .call { savedApp ->
                            events.emit(
                                transitionEvidence(
                                    savedApp,
                                    application.status.name,
                                    st.newState,
                                    disbursedBy,
                                    OriginationActorKind.HUMAN,
                                    "disbursement booked",
                                ),
                            )
                        }
                        .map { saved }
            }
        }

    private fun newLoan(application: LoanApplication, loanId: LoanId = LoanId.random()): Loan {
        val now = OffsetDateTime.now(clock)
        return Loan(
            id = loanId,
            applicationId = application.id,
            partyId = application.partyId,
            principal = application.requestedAmount,
            nominalAnnualRate = application.nominalAnnualRate,
            rateTerms = application.rateTerms,
            termPeriods = application.termPeriods,
            periodsPerYear = application.periodsPerYear,
            method = application.method,
            firstDueDate = application.firstDueDate,
            disbursedAt = now,
            createdAt = now,
        )
    }

    private fun scheduleRows(loan: Loan): List<LoanInstallment> {
        // Generate the contractual schedule from the pure libs primitive.
        val schedule = Amortization.schedule(
            principal = loan.principal,
            nominalAnnualRate = loan.nominalAnnualRate,
            termPeriods = loan.termPeriods,
            firstDueDate = loan.firstDueDate,
            periodsPerYear = loan.periodsPerYear,
            method = loan.method,
        )
        return schedule.installments.map { i ->
            LoanInstallment(
                loanId = loan.id,
                number = i.number,
                dueDate = i.dueDate,
                openingBalance = i.openingBalance,
                principal = i.principal,
                interest = i.interest,
                payment = i.payment,
                closingBalance = i.closingBalance,
            )
        }
    }

    @Suppress("LongMethod") // Existing local booking and two remote cash calls.
    private fun bookLoan(application: LoanApplication, disbursedBy: String): Uni<Loan> {
        val loan = newLoan(application)
        val rows = scheduleRows(loan)
        // One transaction for every LOCAL write of the booking (#11626): the loan row, its
        // schedule, the DISBURSED claim on the application and the transition evidence commit
        // together or not at all. Measured before this: three transaction ids for one request
        // (loan, application, outbox), so a crash between them left a loan with a schedule that no
        // claim and no event referenced. The application row is locked for the duration, which
        // also serialises two concurrent disbursements of one application — the loser now finds
        // the row no longer READY_TO_DISBURSE and rolls back its loan instead of orphaning it.
        //
        // The ledger posting and the borrower credit that follow are remote calls and stay
        // OUTSIDE this transaction on purpose: a database transaction must not wait on another
        // service, and `loan.disbursed` is emitted only once the money has actually moved.
        return applications.withLocked(application.id) { locked ->
            if (locked == null || locked.status != OriginationState.READY_TO_DISBURSE) {
                Uni.createFrom().failure(
                    IllegalStateException(
                        "Application ${application.id} is no longer READY_TO_DISBURSE: ${locked?.status}",
                    ),
                )
            } else {
                bookLocally(loan, rows, application, disbursedBy)
            }
        }
            .flatMap { saved ->
                // Cash leaves the bank in two bookings, not one. The ledger journal below only ever
                // touches internal GL accounts (Loans Receivable, Funding Clearing — see
                // LendingJournalFactory's KDoc); it records that the bank now holds a loan asset, but
                // it does not, and structurally cannot, move a customer's balance. Without the credit
                // that follows it, the borrower is left owing a loan they were never paid — confirmed
                // live: 44 active loans, 6.6M CZK principal, none of it ever reaching an account (#3931).
                //
                // The credit resolves the borrower's own CURRENT account and asks transaction-service
                // to book it — the same two-step shape account-service already uses for the welcome
                // bonus. It fails loud on either step: a lookup miss or a failed credit surfaces as a
                // failed disbursement rather than a loan silently booked with nowhere for the money to
                // go. (The origination state was already claimed DISBURSED above; making that claim and
                // this credit atomic together is the pre-existing gap #3850 already tracks, not new
                // scope here — a failure past this point needs the same operator attention #3850 does.)
                ledger.post(
                    LedgerPosting(
                        "loan:${saved.id.value}:disbursement",
                        saved.partyId,
                        saved.principal,
                        PostingKind.DISBURSEMENT,
                    ),
                )
                    .flatMap {
                        borrowerAccounts.findCurrentAccount(saved.partyId, saved.principal.currency.code)
                    }
                    .flatMap { accountId ->
                        if (accountId == null) {
                            Uni.createFrom().failure<Unit>(
                                IllegalStateException(
                                    "Loan ${saved.id.value}: party ${saved.partyId} has no active " +
                                        "CURRENT account in ${saved.principal.currency.code} — " +
                                        "disbursement booked to the ledger but the borrower was not paid",
                                ),
                            )
                        } else {
                            borrowerCredit.credit(
                                LoanCashReferences.disbursementCredit(saved.id),
                                accountId,
                                saved.principal,
                            )
                        }
                    }
                    .flatMap {
                        val cashConfirmedAt = clock.instant()
                        applications.withLocked(application.id) {
                            events.emit(disbursementEvent(saved)).call { _ ->
                                events.emitExposureFact(
                                    saved,
                                    LoanExposureChange.Disbursed(cashConfirmedAt),
                                    saved.disbursedAt.toInstant(),
                                )
                            }
                        }
                    }
                    .map { saved }
            }
    }

    private fun LoanApplication.requiresFosPermit(): Boolean =
        catalogSnapshot != null && jurisdiction != null && jurisdiction != DOMESTIC_MARKET.code

    private fun signFos(app: LoanApplication, request: SignApplicationRequest, actor: String): Uni<LoanApplication> {
        val command = FosCommand(actor, SyntheticTaintKafkaRail.currentlyTainted(), artefactHash = request.artefactHash)
        return stageFos(app.id, FosAction.SIGN, command).flatMap(::finishFosSignature)
    }

    private fun disburseFos(app: LoanApplication, actor: String): Uni<Loan> {
        val command = FosCommand(actor, SyntheticTaintKafkaRail.currentlyTainted())
        return fosOperations.find(app.id.value, FosAction.DISBURSE).flatMap { existing ->
            if (existing != null) {
                stageFos(app.id, FosAction.DISBURSE, command.copy(cash = existing.command.cash))
            } else {
                validateFosActor(app, FosAction.DISBURSE, actor)
                borrowerAccounts.findCurrentAccount(app.partyId, app.requestedAmount.currency.code).flatMap { account ->
                    checkNotNull(account) { "Borrower has no eligible current account" }
                    val cash = FosCash(account, LocalDate.now(clock))
                    stageFos(app.id, FosAction.DISBURSE, command.copy(cash = cash))
                }
            }
        }.flatMap(::finishFosDisbursement)
    }

    private fun validateFosActor(app: LoanApplication, action: FosAction, actor: String) {
        require(actor.isNotBlank()) { "Passport commitment actor is required" }
        if (lacksDecision(app)) throw decisionMissing(app)
        if (action == FosAction.SIGN) {
            check(app.status == OriginationState.AWAITING_SIGNATURE) { "Application is not awaiting signature" }
            return
        }
        check(app.status == OriginationState.READY_TO_DISBURSE) { "Application is not ready to disburse" }
        if (actor == app.decidedBy || actor == app.proposedBy) {
            throw OriginationRefusedException(
                OriginationRefusedException.SEGREGATION_OF_DUTIES,
                "Disburser must differ from the proposer and the approver",
            )
        }
    }

    private fun stageFos(id: LoanApplicationId, action: FosAction, command: FosCommand): Uni<FosOperation> =
        applications.withLocked(id) { current ->
            val app = checkNotNull(current) { "Passport application no longer exists" }
            fosOperations.route(id.value).flatMap { route ->
                check(route != null && route.route.hostCountry == app.jurisdiction) {
                    "Application has no verified passport route"
                }
                requireCommitmentMode(route.route.mode)
                fosOperations.find(id.value, action).flatMap { existing ->
                    if (existing != null) {
                        check(existing.command == command && !existing.refused) {
                            "Passport operation has a different command or was refused"
                        }
                        Uni.createFrom().item(existing)
                    } else {
                        validateFosActor(app, action, command.actor)
                        val operation = FosOperation(Ids.newId(), id.value, action, command)
                        checkFosPrerequisite(operation).flatMap {
                            fosOperations.stage(operation)
                        }.replaceWith(operation)
                    }
                }
            }
        }

    private fun checkFosPrerequisite(operation: FosOperation): Uni<Unit> = if (operation.action == FosAction.SIGN) {
        Uni.createFrom().item(Unit)
    } else {
        fosOperations.find(operation.applicationId, FosAction.SIGN).invoke { signature ->
            check(signature?.admitted == true) { "Passport disbursement requires a confirmed signature" }
        }.replaceWith(Unit)
    }

    private fun admitFos(operation: FosOperation): Uni<Unit> {
        val applicationId = LoanApplicationId(operation.applicationId)
        return applications.findById(applicationId).flatMap { app ->
            val current = checkNotNull(app) { "Passport application no longer exists" }
            val revision = checkNotNull(current.catalogSnapshot) { "Missing pinned catalogue revision" }
            fosOperations.route(operation.applicationId).flatMap { pin ->
                check(pin != null && pin.route.hostCountry == current.jurisdiction) {
                    "Verified passport route changed"
                }
                requireCommitmentMode(pin.route.mode)
                if (operation.admitted) {
                    Uni.createFrom().item(Unit)
                } else {
                    fosCatalogue.admit(operation, pin, current.partyId, revision)
                }
            }
        }.onFailure(FosCommitmentRefused::class.java).call { _ ->
            applications.withLocked(applicationId) { fosOperations.refuse(operation.id) }
        }
    }

    private fun finishFosSignature(operation: FosOperation): Uni<LoanApplication> = admitFos(operation).flatMap {
        applications.withLocked(LoanApplicationId(operation.applicationId)) { row ->
            val app = checkNotNull(row)
            if (app.signatureRecordedAt != null) {
                check(app.signatureArtefactHash == operation.command.artefactHash)
                Uni.createFrom().item(app)
            } else {
                validateFosActor(app, FosAction.SIGN, operation.command.actor)
                fosOperations.admit(operation.id)
                    .flatMap {
                        commitSignature(
                            app,
                            OriginationState.SIGNED,
                            checkNotNull(operation.command.artefactHash),
                            operation.command.actor,
                        )
                    }
            }
        }
    }.call { app ->
        if (operation.completed) {
            Uni.createFrom().item(Unit)
        } else {
            armTimers(app.id, app.status, reflectionDaysFor(app)).flatMap { fosOperations.complete(operation.id) }
        }
    }

    private fun finishFosDisbursement(operation: FosOperation): Uni<Loan> = admitFos(operation).flatMap {
        applications.withLocked(LoanApplicationId(operation.applicationId)) { row ->
            val app = checkNotNull(row)
            val loanId = LoanId(operation.id)
            if (app.status == OriginationState.DISBURSED) {
                loans.findById(loanId).map { loan -> checkNotNull(loan) { "Passport booked loan is missing" } }
            } else {
                validateFosActor(app, FosAction.DISBURSE, operation.command.actor)
                val loan = newLoan(app, loanId)
                fosOperations.admit(operation.id).flatMap {
                    bookLocally(loan, scheduleRows(loan), app, operation.command.actor)
                }
            }
        }
    }.flatMap { loan ->
        if (operation.completed) {
            Uni.createFrom().item(loan)
        } else {
            fosOperations.route(operation.applicationId).flatMap { pin ->
                val route = checkNotNull(pin).route
                val branchBookId = route.establishmentId.takeIf { route.mode == PassportMode.BRANCH }
                finishFosCash(operation, loan, branchBookId)
            }
        }
    }

    private fun finishFosCash(operation: FosOperation, loan: Loan, branchBookId: UUID?): Uni<Loan> {
        val cash = checkNotNull(operation.command.cash)
        return ledger.postConfirmedDisbursement(
            LedgerPosting(
                "loan:${loan.id.value}:disbursement",
                loan.partyId,
                loan.principal,
                PostingKind.DISBURSEMENT,
                accountingDate = cash.date,
                branchBookId = branchBookId,
            ),
        ).flatMap {
            borrowerCredit.creditOn(
                LoanCashReferences.disbursementCredit(loan.id),
                cash.accountId,
                loan.principal,
                cash.date,
            )
        }.flatMap {
            applications.withLocked(loan.applicationId) {
                fosOperations.find(operation.applicationId, FosAction.DISBURSE).flatMap { current ->
                    if (checkNotNull(current).completed) {
                        Uni.createFrom().item(Unit)
                    } else {
                        events.emit(disbursementEvent(loan))
                            .call { _ ->
                                events.emitExposureFact(
                                    loan,
                                    LoanExposureChange.Disbursed(clock.instant()),
                                    loan.disbursedAt.toInstant(),
                                )
                            }.call { _ -> fosOperations.complete(operation.id) }
                    }
                }
            }
        }.replaceWith(loan)
    }

    fun resumeFosOperation(operation: FosOperation): Uni<Unit> = when (operation.action) {
        FosAction.SIGN -> finishFosSignature(operation).replaceWith(Unit)
        FosAction.DISBURSE -> finishFosDisbursement(operation).replaceWith(Unit)
    }

    private fun disbursementEvent(loan: Loan) = LendingOutboxMessage(
        aggregateId = loan.id.value,
        eventType = "loan.disbursed",
        // #3914: occurredAt is the disbursement instant recorded by the aggregate.
        // #3994/#5256: sourceService provides event-sourced audit attribution.
        payload = """{"aggregateType":"LOAN","aggregateId":"${loan.id.value}",""" +
            """"loanId":"${loan.id.value}","partyId":"${loan.partyId}",""" +
            // #11107: optional human contract number.
            (loan.contractNumber?.let { """"contractNumber":"$it",""" } ?: "") +
            """"principal":"${loan.principal}",""" +
            // ADR-0314 D5: the rate terms distinguish fixed and floating loans.
            loan.rateTerms.jsonFields() +
            """"occurredAt":"${loan.disbursedAt.toInstant()}",""" +
            """"sourceService":"lending"}""",
    )

    // --- Servicing ----------------------------------------------------------------------------------

    override fun getLoan(id: LoanId): Uni<Loan?> = loans.findById(id)

    override fun getSchedule(id: LoanId): Uni<List<LoanInstallment>> = installments.findByLoan(id)

    override fun listLoans(partyId: UUID): Uni<List<Loan>> = loans.findByParty(partyId)

    override fun partyHasOverdueLoan(partyId: UUID): Uni<Boolean> = loans.findByParty(partyId).flatMap { book ->
        // Same accounting day as the provisioning cycle that emits loan.stage_changed.
        // LocalDate.now(clock) is the UTC date and lags Prague after midnight.
        anyOverdue(book.filter { it.status !in ARREARS_CLOSED_STATES }, AccountingClock.bank(clock).today())
    }

    private fun anyOverdue(open: List<Loan>, asOf: LocalDate): Uni<Boolean> {
        val loan = open.firstOrNull() ?: return Uni.createFrom().item(false)
        return installments.findByLoan(loan.id).flatMap { schedule ->
            val oldestUnpaid = schedule.filter { !it.paid }.minByOrNull { it.dueDate }?.dueDate
            if (Delinquency.daysPastDue(oldestUnpaid, asOf) > 0) {
                Uni.createFrom().item(true)
            } else {
                anyOverdue(open.drop(1), asOf)
            }
        }
    }

    override fun listActiveLoans(limit: Int): Uni<List<Loan>> = loans.findActive(limit.coerceIn(1, MAX_LIST_LIMIT))

    override fun recordRepayment(loanId: LoanId, installmentId: UUID): Uni<LoanInstallment> =
        loans.withLocked(loanId) { loan ->
            when {
                loan == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Loan not found: $loanId"))
                // A WRITTEN_OFF loan's installments still read paid=false / interestAccrued=true —
                // writeOff derecognizes on the ledger and never mutates the rows. Without this guard a
                // recovery payment posts PRINCIPAL_REPAYMENT against an asset already credited off by
                // WRITE_OFF, and INTEREST_SETTLEMENT against a receivable already credited off by
                // WRITE_OFF_INTEREST — driving both GLs negative. The idempotency keys differ, so the
                // ledger cannot collapse them.
                //
                // A recovery on a written-off loan is NOT a repayment: the asset is gone, so there is
                // nothing to reduce. It is Dr Funding Clearing / Cr Loan Loss Expense (recovery income)
                // and needs its own use case — refused here rather than silently mis-booked (#1245).
                loan.status == LoanStatus.WRITTEN_OFF ->
                    Uni.createFrom().failure(
                        IllegalStateException(
                            "Loan $loanId is WRITTEN_OFF: a recovery is not a repayment and must be " +
                                "booked as recovery income, not against a derecognized asset",
                        ),
                    )
                loan.status in CLOSED_EXPOSURE_STATES ->
                    Uni.createFrom().failure(IllegalStateException("Loan has no recognized exposure"))
                else -> recordRepaymentAgainst(loan, installmentId).call { paid ->
                    installments.findByLoan(loanId).flatMap { rows ->
                        // The UPDATE can leave the just-paid entity cached on this reactive session.
                        // Use the successful write result for that installment and the rows for the rest.
                        val unpaid = rows.filterNot { it.paid || it.id == paid.id }
                        val updated = if (rows.isNotEmpty() && rows.all { it.paid }) {
                            provisioning.releaseAllowance(loan, events, LocalDate.now(clock))
                                .flatMap { loans.update(loan.copy(status = LoanStatus.CLOSED)) }
                        } else {
                            Uni.createFrom().item(loan)
                        }
                        updated.flatMap { current ->
                            val principal = unpaid.fold(Money.zero(loan.principal.currency.code)) { total, row ->
                                total + row.principal
                            }
                            events.emitExposureFact(
                                current,
                                LoanExposureChange.Repaid(paid, principal),
                                requireNotNull(paid.paidAt).toInstant(),
                            )
                        }
                    }
                }
            }
        }

    private fun recordRepaymentAgainst(loan: Loan, installmentId: UUID): Uni<LoanInstallment> {
        val loanId = loan.id
        return installments.findByLoan(loanId).flatMap { schedule ->
            val target = schedule.firstOrNull { it.id == installmentId }
            when {
                target == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Installment not found on loan $loanId"))
                target.paid ->
                    Uni.createFrom().failure(IllegalStateException("Installment already paid"))
                else -> {
                    val paidAt = OffsetDateTime.now(clock)
                    // #11487: the repayment's customer-facing leg. The ledger journal below books the
                    // cash as RECEIVED (Dr Funding Clearing), so the borrower's own account must be
                    // debited for the same installment, or clearing holds cash no customer ever paid.
                    // It runs FIRST and fails loud: no current account, or a refused debit (e.g.
                    // insufficient funds), leaves the installment unpaid and nothing posted. The
                    // reference is per installment, so a retried call replays instead of charging twice,
                    // and the four-eyes cash reconstruction for historic repayments uses the same key.
                    debitBorrower(loan, target)
                        .flatMap { installments.markPaid(installmentId, paidAt) }
                        .flatMap { written ->
                            check(written == 1) { "Repayment did not mark its installment paid" }
                            // Split posting: principal repayment + the interest leg. If the scheduled pass already
                            // accrued this installment's interest income, the cash only *settles* the receivable
                            // (INTEREST_SETTLEMENT); otherwise it is repaid early and we recognize income directly
                            // (INTEREST). Either way interest income is booked exactly once.
                            val interestKind =
                                if (target.interestAccrued) PostingKind.INTEREST_SETTLEMENT else PostingKind.INTEREST
                            ledger.post(
                                LedgerPosting(
                                    "loan:$loanId:inst:${target.number}:principal",
                                    target.loanId.value,
                                    target.principal,
                                    PostingKind.PRINCIPAL_REPAYMENT,
                                ),
                            )
                                .flatMap {
                                    ledger.post(
                                        LedgerPosting(
                                            "loan:$loanId:inst:${target.number}:interest",
                                            target.loanId.value,
                                            target.interest,
                                            interestKind,
                                        ),
                                    )
                                }
                                .map { target.copy(paid = true, paidAt = paidAt) }
                        }
                }
            }
        }
    }

    private fun debitBorrower(loan: Loan, installment: LoanInstallment): Uni<Unit> {
        val amount = installment.principal + installment.interest
        if (amount.amount.signum() == 0) return Uni.createFrom().item(Unit)
        return borrowerAccounts.findCurrentAccount(loan.partyId, amount.currency.code).flatMap { accountId ->
            if (accountId == null) {
                Uni.createFrom().failure(
                    IllegalStateException(
                        "Loan ${loan.id.value}: party ${loan.partyId} has no active CURRENT account in " +
                            "${amount.currency.code} to debit installment ${installment.number}; repayment not recorded",
                    ),
                )
            } else {
                borrowerCredit.debit(
                    LoanCashReferences.repaymentDebit(loan.id, installment.number),
                    accountId,
                    amount,
                    BorrowerCreditPort.REPAYMENT,
                )
            }
        }
    }

    // --- Servicing posting loop: accrual-basis interest recognition ----------------------------------

    /**
     * Recognize interest income for every installment that has fallen due but is not yet accrued
     * (IAS 1 accrual basis), booking each to the ledger as an accrual against a receivable. Idempotent:
     * the `interestAccrued` flag is set per row, so a re-run never double-recognizes. Repayment later
     * settles the receivable rather than re-recognizing income (see [recordRepayment]).
     *
     * Reads `limit + 1` rows and accrues at most [limit]: the extra row is only a probe, so a pass the
     * batch cap cut short reports [AccrualOutcome.truncated] instead of looking complete (ADR-0342).
     */
    override fun accrueDueInterest(asOf: LocalDate, limit: Int, deadline: java.time.Instant?): Uni<AccrualOutcome> =
        installments.findAccruable(asOf, limit + 1).flatMap { found ->
            val due = found.take(limit)
            Multi.createFrom().iterable(due)
                // Checked per installment: past the deadline the rest of the batch is left for the
                // next pass (null = skipped), and the outcome says the pass was cut short.
                .onItem().transformToUniAndConcatenate { installment ->
                    if (deadline != null && !clock.instant().isBefore(deadline)) {
                        Uni.createFrom().nullItem<LoanInstallment>()
                    } else {
                        accrueOne(installment, asOf).map<LoanInstallment?> { it }
                    }
                }
                .collect().asList()
                .map { results ->
                    val accrued = results.filterNotNull()
                    AccrualOutcome(
                        asOf = asOf,
                        installmentsAccrued = accrued.size,
                        journalsPosted = accrued.count { it.interest.isPositive() },
                        truncated = found.size > limit || accrued.size < due.size,
                    )
                }
        }

    private fun accrueOne(installment: LoanInstallment, asOf: LocalDate): Uni<LoanInstallment> =
        accrualProgress.begin(installment, asOf) {
            if (!installment.interest.isPositive()) {
                null
            } else {
                ledger.prepareAccrual(
                    LedgerPosting(
                        "loan:${installment.loanId.value}:inst:${installment.number}:accrual",
                        installment.loanId.value,
                        installment.interest,
                        PostingKind.INTEREST_ACCRUAL,
                        accountingDate = AccountingClock.bank(clock).today(),
                    ),
                )
            }
        }.flatMap { intent ->
            if (intent.completed) {
                Uni.createFrom().item(installment)
            } else if (intent.posting == null) {
                accrualProgress.complete(intent, null, OffsetDateTime.now(clock)).replaceWith(installment)
            } else {
                ledger.postPreparedAccrual(intent.posting).flatMap { receipt ->
                    accrualProgress.complete(intent, receipt, OffsetDateTime.now(clock))
                }.replaceWith(installment)
            }
        }

    // --- Write-off (collections terminal step, IFRS 9 Stage 3 → derecognition) -----------------------

    override fun writeOff(loanId: LoanId, request: WriteOffRequest): Uni<Loan> = loans.withLocked(loanId) { loan ->
        when {
            loan == null ->
                Uni.createFrom().failure(IllegalArgumentException("Loan not found: $loanId"))
            loan.status in CLOSED_EXPOSURE_STATES ->
                Uni.createFrom().failure(
                    IllegalStateException("A derecognized loan cannot be written off: ${loan.status}"),
                )
            else -> installments.findByLoan(loanId).flatMap { schedule ->
                val outstanding = outstandingBalance(loan, schedule)
                if (!outstanding.isPositive()) {
                    Uni.createFrom().failure(
                        IllegalStateException("Nothing to write off: outstanding balance is zero"),
                    )
                } else {
                    // Book the loss and remove the asset from the books; we never mutate balances ourselves.
                    // Ledger first, row mutation last (as accrueOne does — NOT recordRepayment, which
                    // marks the row paid before posting): a crash between them leaves the loan ACTIVE and
                    // the retry replays the same idempotency keys, which the ledger collapses.
                    ledger.post(
                        LedgerPosting(
                            "loan:${loanId.value}:writeoff",
                            loan.partyId,
                            outstanding,
                            PostingKind.WRITE_OFF,
                        ),
                    )
                        .flatMap { derecognizeAccruedInterest(loan, schedule) }
                        .flatMap { provisioning.releaseAllowance(loan, events, LocalDate.now(clock)) }
                        .flatMap { loans.update(loan.copy(status = LoanStatus.WRITTEN_OFF)) }
                        .flatMap { written ->
                            // #3914: Loan carries no writtenOffAt column, so the derecognition instant is read
                            // from the clock at the point the write-off completes — the house convention
                            // already used by TerminationService and OriginationDecisionService. Emitted
                            // once into a local so payload and any future reuse cannot disagree.
                            val writtenOffAt = clock.instant()
                            // Issue #3994/#5256: see the loan.disbursed sourceService comment above.
                            val wPayload = """{"aggregateType":"LOAN","aggregateId":"${written.id.value}",""" +
                                """"loanId":"${written.id.value}",""" +
                                """"partyId":"${written.partyId}",""" +
                                """"writtenOff":"$outstanding",""" +
                                """"writtenOffBy":"${request.writtenOffBy}",""" +
                                """"occurredAt":"$writtenOffAt",""" +
                                """"sourceService":"lending"}"""
                            events.emit(
                                LendingOutboxMessage(
                                    aggregateId = written.id.value,
                                    eventType = "loan.written_off",
                                    payload = wPayload,
                                ),
                            ).call { _ ->
                                events.emitExposureFact(written, LoanExposureChange.Ended, writtenOffAt)
                            }.map { written }
                        }
                }
            }
        }
    }

    /**
     * Derecognize the loan's accrued-but-unpaid interest receivable at write-off. Every unpaid
     * installment the servicing pass already accrued has an Interest Receivable balance the principal-only
     * [PostingKind.WRITE_OFF] never touches and would otherwise orphan on the books forever.
     *
     * The income stays recognized: an installment can only be accrued once it has fallen due
     * (`findAccruable` gates on `dueDate <= asOf`), so it was genuinely earned — what failed is
     * collection, and an uncollectible receivable is a credit loss, not a revenue reversal.
     *
     * ONE POSTING PER INSTALLMENT, deliberately. An aggregate `loan:<id>:writeoff:interest` key over a
     * summed amount looks simpler and is unsafe: the loan is still ACTIVE until `loans.update` runs, so
     * `findAccruable` can accrue another installment between a crash and the retry. The retry would then
     * recompute a LARGER sum under the SAME key, and the ledger — which dedupes on the key without
     * comparing payloads — would silently return the smaller original journal, stranding the difference
     * on the GL forever. Per-installment keys make a newly-accrued row post its own journal and the
     * already-handled ones collapse, which is correct under any interleaving (#1245).
     */
    private fun derecognizeAccruedInterest(loan: Loan, schedule: List<LoanInstallment>): Uni<Unit> {
        val accruedUnpaid = schedule.filter { !it.paid && it.interestAccrued && it.interest.isPositive() }
        if (accruedUnpaid.isEmpty()) {
            return Uni.createFrom().item(Unit)
        }
        return Multi.createFrom().iterable(accruedUnpaid)
            .onItem().transformToUniAndConcatenate { installment ->
                ledger.post(
                    LedgerPosting(
                        "loan:${loan.id.value}:inst:${installment.number}:writeoff-interest",
                        loan.partyId,
                        installment.interest,
                        PostingKind.WRITE_OFF_INTEREST,
                    ),
                )
            }
            .collect().asList()
            .replaceWith(Unit)
    }

    // --- Reschedule / restructuring (forbearance, issue #667/#668) ----------------------------------

    /**
     * Replace an ACTIVE loan's remaining unpaid schedule with a new contractual repayment plan. The
     * new schedule is generated from the outstanding balance (net of any [RescheduleRequest.principalForgiveness])
     * at the new rate/term/first-due-date, via the same pure [Amortization.schedule] primitive
     * [bookLoan] uses at origination. Already-paid installments are untouched; new rows continue the
     * installment numbering after the last paid one, so a future repayment's ledger reference
     * (`"loan:<id>:inst:<number>:..."`) can never collide with an already-posted one.
     */
    @Suppress("LongMethod") // reschedule mirrors bookLoan's shape: validation + schedule build + persist + post
    override fun reschedule(loanId: LoanId, request: RescheduleRequest, rescheduledBy: String): Uni<Loan> =
        loans.findById(loanId).flatMap { loan ->
            when {
                loan == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Loan not found: $loanId"))
                loan.status != LoanStatus.ACTIVE ->
                    Uni.createFrom().failure(
                        IllegalStateException("Only an ACTIVE loan can be rescheduled: ${loan.status}"),
                    )
                rescheduledBy.isBlank() ->
                    Uni.createFrom().failure(IllegalArgumentException("Rescheduler identity is required"))
                request.newTermPeriods <= 0 ->
                    Uni.createFrom().failure(IllegalArgumentException("New term must be at least one period"))
                request.newNominalAnnualRate.signum() < 0 ->
                    Uni.createFrom().failure(IllegalArgumentException("New nominal rate cannot be negative"))
                request.principalForgiveness.amount.signum() < 0 ->
                    Uni.createFrom().failure(IllegalArgumentException("Principal forgiveness cannot be negative"))
                else -> installments.findByLoan(loanId).flatMap { schedule ->
                    rescheduleAgainst(loan, schedule, request, rescheduledBy)
                }
            }
        }

    private fun rescheduleAgainst(
        loan: Loan,
        schedule: List<LoanInstallment>,
        request: RescheduleRequest,
        rescheduledBy: String,
    ): Uni<Loan> {
        val outstanding = outstandingBalance(loan, schedule)
        if (!outstanding.isPositive()) {
            return Uni.createFrom().failure(IllegalStateException("Nothing to reschedule: outstanding balance is zero"))
        }
        // A newFirstDueDate on or before an already-accrued installment's dueDate re-charges a period
        // that was already recognized: the old accrual (now capitalized into newPrincipal) AND the new
        // schedule's first installment both cover it. Nothing rejected this before — it double-charged
        // on the pre-capitalization code too, just by a smaller amount. Forbearance moves due dates
        // FORWARD; a backdated one is a data error, not a business case.
        val lastAccruedDue = schedule.filter { !it.paid && it.interestAccrued }.maxOfOrNull { it.dueDate }
        if (lastAccruedDue != null && !request.newFirstDueDate.isAfter(lastAccruedDue)) {
            return Uni.createFrom().failure(
                IllegalArgumentException(
                    "newFirstDueDate ${request.newFirstDueDate} must be after the last accrued " +
                        "installment's dueDate $lastAccruedDue — interest for that period is already " +
                        "recognized and would be charged twice",
                ),
            )
        }
        if (request.principalForgiveness.amount > outstanding.amount) {
            return Uni.createFrom().failure(
                IllegalArgumentException(
                    "Forgiveness ${request.principalForgiveness} exceeds outstanding balance $outstanding",
                ),
            )
        }
        // Accrued-but-unpaid interest on the installments this reschedule is about to discard. Each such
        // row already posted an INTEREST_ACCRUAL whose INTEREST_SETTLEMENT can now never happen, so the
        // receivable would be stranded on the GL forever (#1245 / audit N-1). It is CAPITALIZED into the
        // restructured principal, not reversed — see [capitalizeAccruedUnpaidInterest].
        val capitalized = accruedUnpaidInterest(loan, schedule)
        val newPrincipal = outstanding.plus(capitalized).minus(request.principalForgiveness)
        // A monotonically-increasing, DURABLY PERSISTED generation number, not just loan.version + 1
        // computed-and-discarded — the idempotency key below must never repeat across two separate
        // reschedules of the same loan, or the second one's forgiveness would replay the first one's
        // journal instead of posting its own (the ledger dedupes on this exact string).
        val generation = loan.version + 1
        val forgive = if (request.principalForgiveness.isPositive()) {
            ledger.post(
                LedgerPosting(
                    "loan:${loan.id.value}:reschedule:$generation:forgiveness",
                    loan.partyId,
                    request.principalForgiveness,
                    PostingKind.RESCHEDULE_FORGIVENESS,
                ),
            )
        } else {
            Uni.createFrom().item(Unit)
        }
        return forgive
            .flatMap { capitalizeAccruedUnpaidInterest(loan, schedule) }
            // Recorded before the schedule changes: these writes commit separately, and a retry of an
            // interrupted reschedule finds the measure by (loan, version) instead of losing it.
            .flatMap { recordForbearanceMeasure(loan, generation, rescheduledBy) }
            .flatMap { buildAndPersistNewSchedule(loan, schedule, newPrincipal, generation, request) }
    }

    /** The granted measure (#9888), with the assessment that stood when it was granted, not a new one. */
    private fun recordForbearanceMeasure(loan: Loan, generation: Long, grantedBy: String): Uni<Unit> =
        provisioning.findLatestByLoan(loan.id).flatMap { latest ->
            forbearance.record(
                ForbearanceMeasure(
                    loanId = loan.id,
                    loanVersion = generation,
                    grantedOn = AccountingClock.bank(clock).today(),
                    wasNonPerforming = latest?.let { it.stage == Ifrs9Stage.STAGE_3 },
                    grantedBy = grantedBy,
                    recordedAt = OffsetDateTime.now(clock),
                ),
            )
        }

    /** Accrued-but-unpaid interest on the installments a reschedule will discard. */
    private fun accruedUnpaidInterest(loan: Loan, schedule: List<LoanInstallment>): Money = schedule
        .filter { !it.paid && it.interestAccrued }
        .fold(Money.zero(loan.principal.currency.code)) { acc, i -> acc.plus(i.interest) }

    /**
     * Roll the accrued-but-unpaid interest of every installment this reschedule discards into the
     * restructured principal: `Dr Loans Receivable / Cr Interest Receivable`, one posting per row.
     *
     * WHY CAPITALIZE AND NOT REVERSE. `interestAccrued` has exactly one writer — `markAccrued`, called
     * only from [accrueOne], fed only by `findAccruable` (`WHERE dueDate <= :asOf`). So every row here
     * has ALREADY FALLEN DUE and its interest was genuinely earned. Reversing the accrual
     * (Dr Interest Income) would un-earn it: the borrower would owe nothing for a period they held the
     * money, no relief would be booked against Loan Loss Expense, and `loan.rescheduled` would report
     * `principalForgiveness: 0.00` while real relief had been granted — debt forgiveness as a silent
     * side effect, bypassing the one mechanism ADR-0028 gives relief: an explicit
     * [PostingKind.RESCHEDULE_FORGIVENESS]. (ADR-0028 does not *say* relief may happen only that way —
     * it is silent on accrued interest at reschedule, which is why this bug existed. The argument above
     * stands on its own; the ADR merely shows relief is meant to be explicit and auditable.) This is
     * also the treatment [derecognizeAccruedInterest] applies on write-off, for the identical fact
     * pattern.
     *
     * The "new schedule re-accrues the same income twice" worry does not apply *given a sane
     * `newFirstDueDate`: [Amortization.schedule] charges `opening × periodRate` from `newFirstDueDate`
     * forward, so a first period starting after the last accrued due date cannot re-charge it. That
     * precondition is enforced in [rescheduleAgainst] — without it, `newFirstDueDate` on or before an
     * accrued installment's `dueDate` double-charges that period (both here and, historically, on the
     * pre-capitalization code).
     *
     * Caveat worth knowing: "fell due therefore earned" is this service's *current* recognition model,
     * not the IFRS 9 test. Under IFRS 9 5.4.1(b) a credit-impaired (Stage 3) asset accrues on the NET
     * carrying amount, not gross — and a delinquent loan being forborne is very likely Stage 3. That
     * indicts [accrueOne]'s gross accrual, not this function: given the accrual happened at gross,
     * capitalizing is the internally consistent exit.
     *
     * Ledger first, row deletion last: a crash between them leaves the old rows in place and the retry
     * replays the same per-installment keys, which the ledger collapses.
     */
    private fun capitalizeAccruedUnpaidInterest(loan: Loan, schedule: List<LoanInstallment>): Uni<Unit> {
        // Zero-interest rows are flagged accrued without ever posting (see accrueOne): nothing to move.
        val accruedUnpaid = schedule.filter { !it.paid && it.interestAccrued && it.interest.isPositive() }
        if (accruedUnpaid.isEmpty()) {
            return Uni.createFrom().item(Unit)
        }
        return Multi.createFrom().iterable(accruedUnpaid)
            .onItem().transformToUniAndConcatenate { installment ->
                ledger.post(
                    LedgerPosting(
                        "loan:${loan.id.value}:inst:${installment.number}:capitalization",
                        loan.partyId,
                        installment.interest,
                        PostingKind.INTEREST_CAPITALIZATION,
                    ),
                )
            }
            .collect().asList()
            .replaceWith(Unit)
    }

    private fun buildAndPersistNewSchedule(
        loan: Loan,
        schedule: List<LoanInstallment>,
        newPrincipal: Money,
        generation: Long,
        request: RescheduleRequest,
    ): Uni<Loan> {
        // Continue numbering after the HIGHEST existing number, not the paid count. Two bugs, both live
        // before this (#1245), both silent:
        //   * `paidCount` recycles a discarded unpaid row's number. That row already posted
        //     "loan:<id>:inst:<n>:accrual", and deleteUnpaid frees the number so UNIQUE(loan_id, number)
        //     does not catch it — so the replacement row's own accrual collapses into the discarded row's
        //     journal and the income is NEVER POSTED.
        //   * recordRepayment pays by installment id with no ordering constraint, so the paid set need not
        //     be a prefix: pay only #5 of 12 and `paidCount` = 1 makes the new row #5 collide with the
        //     SURVIVING paid row #5 — a hard UNIQUE violation.
        // maxOfOrNull runs over the full schedule (paid + about-to-be-deleted), and surviving paid rows
        // always hold numbers below the new block, so numbering is strictly monotonic across generations.
        val lastNumber = schedule.maxOfOrNull { it.number } ?: 0
        val newSchedule = Amortization.schedule(
            principal = newPrincipal,
            nominalAnnualRate = request.newNominalAnnualRate,
            termPeriods = request.newTermPeriods,
            firstDueDate = request.newFirstDueDate,
            periodsPerYear = loan.periodsPerYear,
            method = loan.method,
        )
        val rows = newSchedule.installments.map { i ->
            LoanInstallment(
                loanId = loan.id,
                number = lastNumber + i.number,
                dueDate = i.dueDate,
                openingBalance = i.openingBalance,
                principal = i.principal,
                interest = i.interest,
                payment = i.payment,
                closingBalance = i.closingBalance,
            )
        }
        return installments.deleteUnpaid(loan.id)
            .flatMap { installments.saveAll(rows) }
            // Persist the bumped version — the durable half of the idempotency key computed above.
            .flatMap { loans.update(loan.copy(version = generation)) }
            .flatMap { updated ->
                val rescheduledAt = clock.instant()
                events.emit(
                    LendingOutboxMessage(
                        aggregateId = updated.id.value,
                        eventType = "loan.rescheduled",
                        // #3914: no rescheduledAt column on Loan; clock at the completed reschedule, same
                        // house convention as write-off above.
                        // Issue #3994/#5256: see the loan.disbursed sourceService comment above.
                        payload = """{"aggregateType":"LOAN","aggregateId":"${updated.id.value}",""" +
                            """"loanId":"${updated.id.value}","partyId":"${updated.partyId}",""" +
                            """"newPrincipal":"$newPrincipal",""" +
                            """"newNominalAnnualRate":"${request.newNominalAnnualRate}",""" +
                            """"newTermPeriods":${request.newTermPeriods},""" +
                            """"principalForgiveness":"${request.principalForgiveness}",""" +
                            """"occurredAt":"$rescheduledAt",""" +
                            """"sourceService":"lending"}""",
                    ),
                ).call { _ ->
                    events.emitExposureFact(updated, LoanExposureChange.Rescheduled(newPrincipal), rescheduledAt)
                }.map { updated }
            }
    }

    // --- Collateral (four-eyes, ADR-0028 follow-up issue #621) --------------------------------------

    override fun register(loanId: LoanId, request: CollateralRequest, registeredBy: String): Uni<Collateral> {
        require(request.haircut.signum() >= 0 && request.haircut <= BigDecimal.ONE) {
            "Haircut must be within [0,1]: ${request.haircut}"
        }
        require(registeredBy.isNotBlank()) { "Registrant identity is required" }
        val now = OffsetDateTime.now(clock)
        // Idempotent replay (ADR-0297, #8351): the natural key of a registration is the full
        // caller-supplied tuple (loan, type, description, market value, haircut) while the
        // original is still PENDING. A retried POST replays the ORIGINAL PENDING collateral
        // instead of stacking a duplicate that a checker could approve twice — two approved
        // identical items would double-count against the loan's LGD. Once the original is decided
        // (APPROVED/REJECTED), an identical new registration is legitimate and persists. No DB
        // backstop (see the ADR): a lost true-concurrency race stacks two PENDING rows, but each
        // still needs its own checker decision, so nothing affects LGD silently.
        return collateral.findByLoan(loanId).flatMap { existing ->
            existing.firstOrNull {
                it.status == CollateralStatus.PENDING &&
                    it.type == request.type &&
                    it.description == request.description &&
                    it.marketValue.currency == request.marketValue.currency &&
                    it.marketValue.amount.compareTo(request.marketValue.amount) == 0 &&
                    it.haircut.compareTo(request.haircut) == 0
            }?.let { twin ->
                Uni.createFrom().item(twin)
            } ?: valuation.revalue(request.type.name, request.marketValue).flatMap { valued ->
                collateral.save(
                    Collateral(
                        loanId = loanId,
                        type = request.type,
                        description = request.description,
                        marketValue = valued,
                        haircut = request.haircut,
                        valuedAt = now,
                        // Four-eyes: registration alone does not make the collateral usable to reduce a
                        // loan's LGD — see applyCollateral, which only sums APPROVED items.
                        status = CollateralStatus.PENDING,
                        registeredBy = registeredBy,
                        createdAt = now,
                    ),
                )
            }
        }
    }

    override fun decide(id: CollateralId, decision: CollateralDecisionRequest, decidedBy: String): Uni<Collateral> =
        collateral.findById(id).flatMap { existing ->
            when {
                existing == null ->
                    Uni.createFrom().failure(IllegalArgumentException("Collateral not found: $id"))
                existing.status != CollateralStatus.PENDING ->
                    Uni.createFrom().failure(
                        IllegalStateException("Collateral is not awaiting a decision: ${existing.status}"),
                    )
                decidedBy.isBlank() ->
                    Uni.createFrom().failure(IllegalArgumentException("Decider identity is required"))
                // Four-eyes: the decider must not be the maker who registered it. Both identities are the
                // authenticated JWT subject (never client-supplied), so this cannot be spoofed.
                decidedBy == existing.registeredBy ->
                    Uni.createFrom().failure(
                        IllegalStateException("Four-eyes violation: approver must differ from registrant"),
                    )
                else -> collateral.update(
                    existing.copy(
                        status = if (decision.approve) CollateralStatus.APPROVED else CollateralStatus.REJECTED,
                        decidedBy = decidedBy,
                        decidedAt = OffsetDateTime.now(clock),
                    ),
                )
            }
        }

    override fun list(loanId: LoanId): Uni<List<Collateral>> = collateral.findByLoan(loanId)

    // --- Provisioning (IFRS 9) ----------------------------------------------------------------------

    override fun assess(loanId: LoanId, asOf: LocalDate): Uni<ProvisioningSnapshot> =
        loans.findById(loanId).flatMap { loan ->
            if (loan == null) {
                Uni.createFrom().failure(IllegalArgumentException("Loan not found: $loanId"))
            } else {
                snapshotFor(loan, asOf)
            }
        }

    /** The IFRS 9 stage/ECL computation shared by the on-demand [assess] read and the scheduled cycle. */
    private fun snapshotFor(loan: Loan, asOf: LocalDate): Uni<ProvisioningSnapshot> =
        installments.findByLoan(loan.id).flatMap { schedule ->
            val outstanding = outstandingBalance(loan, schedule)
            val oldestUnpaidDue = schedule.filter { !it.paid }.minByOrNull { it.dueDate }?.dueDate
            val dpd = Delinquency.daysPastDue(oldestUnpaidDue, asOf)
            riskParameters.parametersFor(loan, outstanding).flatMap { inputs ->
                collateral.findByLoan(loan.id).map { registered ->
                    val adjustedInputs = applyCollateral(inputs, registered)
                    val ecl = Ifrs9.assess(
                        daysPastDue = dpd,
                        inputs = adjustedInputs,
                        sicr = loan.status == LoanStatus.DELINQUENT,
                        creditImpaired = loan.status in setOf(
                            LoanStatus.DEFAULTED,
                            LoanStatus.FORBEARANCE_ASSESSED,
                            LoanStatus.TERMINATION_NOTICED,
                            LoanStatus.ACCELERATED,
                        ),
                    )
                    ProvisioningSnapshot(
                        loanId = loan.id,
                        asOf = asOf,
                        outstandingBalance = outstanding,
                        daysPastDue = dpd,
                        bucket = Delinquency.bucket(dpd),
                        stage = ecl.stage,
                        horizon = ecl.horizon,
                        expectedCreditLoss = ecl.expectedCreditLoss,
                        modelVersion = adjustedInputs.modelVersion,
                    )
                }
            }
        }

    /**
     * Collateral-adjusted LGD (ADR-0028 D1, first increment; four-eyes-filtered per the ADR-0028
     * follow-up, issue #621). Sums every **APPROVED** [registered] collateral item's haircut-adjusted
     * value (`marketValue * (1 - haircut)`, all items must share [inputs]' `exposureAtDefault` currency —
     * the loan book is single-currency) and reduces [inputs]' flat LGD by that cover relative to the
     * exposure, via the pure [Ifrs9.collateralAdjustedLgd]. PD is deliberately left untouched by this
     * increment.
     *
     * A [CollateralStatus.PENDING] or [CollateralStatus.REJECTED] item is excluded: a single maker
     * registering an inflated collateral value must not be able to unilaterally lower a loan's
     * provisioning before a different checker approves it (the four-eyes gap this increment closes).
     *
     * A loan with no APPROVED collateral (the common/default case today, and every loan before this
     * increment shipped) takes the empty-after-filter short-circuit and returns [inputs] unchanged —
     * byte-identical to pre-collateral behaviour, no regression for the existing loan book.
     *
     * **First-pass caveats (see [Ifrs9.collateralAdjustedLgd] and the ADR-0028 delivery note):** no
     * real-time revaluation — this reads whatever `marketValue`/`haircut` was last declared/revalued at
     * registration time, which can be stale; no legal perfection-of-security-interest verification — a
     * registered collateral row is a data claim, not a confirmed enforceable priority.
     */
    private fun applyCollateral(inputs: EclInputs, registered: List<Collateral>): EclInputs {
        val approved = registered.filter { it.status == CollateralStatus.APPROVED }
        if (approved.isEmpty()) return inputs
        val currency = inputs.exposureAtDefault.currency
        val haircutAdjustedTotal = approved
            .filter { it.marketValue.currency == currency }
            .fold(BigDecimal.ZERO) { acc, item ->
                acc + item.marketValue.amount.multiply(BigDecimal.ONE - item.haircut)
            }
        val effectiveLgd = Ifrs9.collateralAdjustedLgd(
            lgd = inputs.lgd,
            haircutAdjustedCollateralValue = haircutAdjustedTotal,
            exposureAtDefault = inputs.exposureAtDefault.amount,
        )
        return inputs.copy(lgd = effectiveLgd)
    }

    // --- Provisioning cycle: scheduled IFRS 9 stage/ECL re-bucketing, delta-vs-prior-period posting ---

    /**
     * Re-buckets every nonterminal exposure's IFRS 9 stage/ECL for [period] and queues the **delta** versus
     * the loan's most recent earlier period to the ledger (mirrors the FX-revaluation delta pattern in
     * `openbank-ledger-service`: a signed movement, zero-delta skipped, never a full re-post). Idempotent
     * per `(loanId, period)` — a loan already provisioned for [period] is left untouched.
     */
    override fun runProvisioningCycle(period: String, asOf: LocalDate, limit: Int): Uni<ProvisioningRunOutcome> {
        require(limit in 1..MAX_PROVISIONING_BATCH) { "Provisioning batch size must be between 1 and 10000" }
        require(period == asOf.toString() || period == java.time.YearMonth.from(asOf).toString()) {
            "Reporting key must match asOf (yyyy-MM-dd or legacy yyyy-MM)"
        }
        return provisionBatch(period, asOf, limit, 0, 0, null)
    }

    private fun provisionBatch(
        period: String,
        asOf: LocalDate,
        limit: Int,
        assessed: Int,
        posted: Int,
        previousBatchIds: Set<LoanId>?,
    ): Uni<ProvisioningRunOutcome> = loans.findUnprovisioned(period, limit).flatMap { active ->
        val batchIds = active.map { it.id }.toSet()
        if (active.isNotEmpty() && batchIds == previousBatchIds) {
            return@flatMap Uni.createFrom().failure(
                IllegalStateException("Provisioning scan made no progress for period $period"),
            )
        }
        Multi.createFrom().iterable(active)
            .onItem().transformToUniAndConcatenate { loan -> provisionOne(loan, period, asOf) }
            .collect().asList()
            .flatMap { results ->
                val total = assessed + results.size
                val journals = posted + results.count { it }
                if (active.size < limit) {
                    Uni.createFrom().item(ProvisioningRunOutcome(period, total, journals))
                } else {
                    provisionBatch(period, asOf, limit, total, journals, batchIds)
                }
            }
    }

    /** Provisions one locked loan; returns whether its allowance changed. */
    private fun provisionOne(loan: Loan, period: String, asOf: LocalDate): Uni<Boolean> =
        loans.withLocked(loan.id) { current ->
            if (current == null || current.status in CLOSED_EXPOSURE_STATES) {
                Uni.createFrom().item(false)
            } else {
                provisioning.findByLoanAndPeriod(current.id, period).flatMap { already ->
                    if (already != null) {
                        Uni.createFrom().item(false)
                    } else {
                        snapshotFor(current, asOf).flatMap { snapshot ->
                            postProvisioningDelta(current, period, snapshot)
                        }
                    }
                }
            }
        }

    /**
     * #3914: both events emitted here carry `occurredAt` = `record.createdAt`, the instant THIS
     * provisioning cycle ran, which is when the stage transition and the ECL delta were determined.
     * The `asOf` field next to it is the accounting DATE and is a different fact. Without
     * `occurredAt`, AuditConsumer records its own ingest time as the business time.
     */
    private fun postProvisioningDelta(loan: Loan, period: String, snapshot: ProvisioningSnapshot): Uni<Boolean> =
        provisioning.findLatestByLoan(loan.id).flatMap { prior ->
            require(prior == null || !prior.asOf.isAfter(snapshot.asOf)) {
                "Cannot provision before the latest assessment"
            }
            val priorEcl = prior?.expectedCreditLoss ?: Money.zero(snapshot.expectedCreditLoss.currency.code)
            val delta = snapshot.expectedCreditLoss.minus(priorEcl)
            val record = LoanProvisioningRecord(
                loanId = loan.id,
                period = period,
                asOf = snapshot.asOf,
                outstandingBalance = snapshot.outstandingBalance,
                daysPastDue = snapshot.daysPastDue,
                bucket = snapshot.bucket,
                stage = snapshot.stage,
                expectedCreditLoss = snapshot.expectedCreditLoss,
                createdAt = OffsetDateTime.now(clock),
                modelVersion = snapshot.modelVersion,
            )
            // A genuine IFRS 9 stage transition (Stage 1/2/3) is a distinct signal from an ECL delta: ECL
            // can move within the same stage (PD/EAD drift), and — first cycle aside — a stage can change
            // with a zero-delta ECL in edge cases. Downstream consumers (e.g. AnaCredit's overdue/stage
            // projection, issue #638) care about the transition itself, not the ledger movement, so this
            // emits independently of whether a provisioning journal posts below.
            val stageChanged = prior != null && prior.stage != snapshot.stage
            val stageEvent = if (stageChanged) {
                events.emit(
                    LendingOutboxMessage(
                        aggregateId = loan.id.value,
                        eventType = "loan.stage_changed",
                        payload = stageChangedPayload(loan, prior!!, snapshot, period, record),
                    ),
                )
            } else {
                Uni.createFrom().item(Unit)
            }
            stageEvent.flatMap {
                if (delta.isZero()) {
                    // ECL unchanged since the last cycle: keep the audit-trail row, post nothing to the
                    // ledger. The stage-changed event (if any) has already been emitted above.
                    provisioning.save(record).map { false }
                } else {
                    events.queueAllowance(
                        loan,
                        "loan:${loan.id.value}:provisioning:$period",
                        delta,
                        snapshot.asOf,
                        provisionedPayload(loan, period, snapshot, delta, record),
                    )
                        .flatMap { provisioning.save(record) }
                        .map { true }
                }
            }
        }

    /**
     * `eventType` is duplicated INTO the body on purpose: anacredit-service's `LoanStageEventConsumer`
     * reads `eventType` via `readTree(payload)` from the message BODY, and the outbox publisher puts
     * the type only in the `ce-type` Kafka header (`OutboxKafkaHeaders`), which a String-payload
     * consumer never sees — without the in-body copy every `loan.stage_changed` was classified
     * IGNORED and the IFRS 9 projection never updated (caught by the anacredit→lending Pact contract,
     * ADR-0063). Same convention as `credit.loan.transition` (TerminationService) and `loan.disbursed`.
     *
     * partyId added for ADR-0220 D6's arrears exclusion (engagement-service's
     * LendingArrearsEventConsumer) — additive field, existing consumers (anacredit-service's
     * LoanStageEventConsumer) parse via readTree and ignore unknown fields, so this cannot break
     * them. `sourceService` (issue #3994/#5256): see the loan.disbursed sourceService comment above.
     */
    private fun stageChangedPayload(
        loan: Loan,
        prior: LoanProvisioningRecord,
        snapshot: ProvisioningSnapshot,
        period: String,
        record: LoanProvisioningRecord,
    ): String = """{"eventType":"loan.stage_changed","aggregateType":"LOAN","aggregateId":"${loan.id.value}",""" +
        """"loanId":"${loan.id.value}","partyId":"${loan.partyId}",""" +
        """"previousStage":"${prior.stage}","newStage":"${snapshot.stage}",""" +
        """"daysPastDue":${snapshot.daysPastDue},"period":"$period","asOf":"${snapshot.asOf}",""" +
        """"occurredAt":"${record.createdAt.toInstant()}","sourceService":"lending"}"""

    /** `sourceService` (issue #3994/#5256): see the loan.disbursed sourceService comment above. */
    private fun provisionedPayload(
        loan: Loan,
        period: String,
        snapshot: ProvisioningSnapshot,
        delta: Money,
        record: LoanProvisioningRecord,
    ): String = """{"aggregateType":"LOAN","aggregateId":"${loan.id.value}",""" +
        """"loanId":"${loan.id.value}","partyId":"${loan.partyId}","period":"$period",""" +
        """"stage":"${snapshot.stage}",""" +
        """"expectedCreditLoss":"${snapshot.expectedCreditLoss}",""" +
        """"delta":"$delta","occurredAt":"${record.createdAt.toInstant()}",""" +
        """"sourceService":"lending"}"""

    /** Outstanding principal = opening balance of the first unpaid installment, else fully repaid. */
    private fun outstandingBalance(loan: Loan, schedule: List<LoanInstallment>): Money {
        val firstUnpaid = schedule.filter { !it.paid }.minByOrNull { it.number }
        return firstUnpaid?.openingBalance ?: Money.zero(loan.principal.currency.code)
    }

    private companion object {
        val DOMESTIC_MARKET = MarketCountry("CZ")
        const val REFUSED_EVENT_TYPE = "credit.application.transition.refused"
        const val FOUR_EYES_ESCALATION_EVENT_TYPE = "credit.application.four_eyes_sla_escalation"
        val REFUSAL_JSON: com.fasterxml.jackson.databind.ObjectMapper = com.fasterxml.jackson.databind.ObjectMapper()
        const val MAX_LIST_LIMIT = 100
        const val MONTHS_PER_YEAR = 12
        val ARREARS_CLOSED_STATES = setOf(
            LoanStatus.CLOSED,
            LoanStatus.SETTLED,
            LoanStatus.UNWOUND,
            LoanStatus.WITHDRAWN,
            LoanStatus.WRITTEN_OFF,
        )
    }
}
