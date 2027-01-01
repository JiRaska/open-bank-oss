// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.identifiers.CollateralId
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.identifiers.LoanApplicationId
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.AmortizationMethod
import com.openbank.libs.lending.DelinquencyBucket
import com.openbank.libs.lending.EclHorizon
import com.openbank.libs.lending.Ifrs9Stage
import com.openbank.libs.lending.origination.CreditProductKind
import com.openbank.libs.lending.origination.OriginationState
import com.openbank.libs.market.PassportMode
import com.openbank.libs.product.ir.RepaymentComponent
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Immutable catalog evidence used to price and constrain an originated loan. */
data class CatalogLoanSnapshot(
    val offeringId: UUID,
    val revisionId: UUID,
    val contentHash: String,
    val schemaVersion: Int,
    /** The revision's repayment allocation order; null on evidence recorded before it was pinned. */
    val allocationOrder: List<RepaymentComponent>? = null,
    /** The revision's signed product IR; null = unknown, see [ProductIrPin]. */
    val productIr: ProductIrPin? = null,
)

/** Servicing and termination lifecycle of a booked loan (ADR-0028, ADR-0215 D1). */
enum class LoanStatus {
    ACTIVE,
    DELINQUENT,
    DEFAULTED,
    FORBEARANCE_ASSESSED,
    TERMINATION_NOTICED,
    ACCELERATED,
    EARLY_REPAYMENT_REQUESTED,
    SETTLEMENT_QUOTED,
    SETTLED,
    WITHDRAWN,
    UNWOUND,
    CLOSED,
    WRITTEN_OFF,
}

/**
 * Termination sub-lifecycle transition guard (ADR-0215 D1). Mirrors the origination
 * machine's philosophy in miniature: the allowed exits are data, validated once here,
 * never re-derived per endpoint. Terminal states have no outgoing transitions.
 */
object LoanTerminationPolicy {
    private val ALLOWED: Map<LoanStatus, Set<LoanStatus>> = mapOf(
        LoanStatus.ACTIVE to setOf(
            LoanStatus.DELINQUENT,
            LoanStatus.EARLY_REPAYMENT_REQUESTED,
            LoanStatus.WITHDRAWN,
            LoanStatus.CLOSED,
        ),
        LoanStatus.DELINQUENT to setOf(LoanStatus.DEFAULTED, LoanStatus.ACTIVE),
        LoanStatus.DEFAULTED to setOf(LoanStatus.FORBEARANCE_ASSESSED),
        LoanStatus.FORBEARANCE_ASSESSED to setOf(LoanStatus.TERMINATION_NOTICED),
        LoanStatus.TERMINATION_NOTICED to setOf(LoanStatus.ACCELERATED),
        LoanStatus.ACCELERATED to setOf(LoanStatus.CLOSED, LoanStatus.WRITTEN_OFF),
        LoanStatus.EARLY_REPAYMENT_REQUESTED to setOf(LoanStatus.SETTLEMENT_QUOTED, LoanStatus.ACTIVE),
        LoanStatus.SETTLEMENT_QUOTED to setOf(LoanStatus.SETTLED, LoanStatus.ACTIVE),
        LoanStatus.SETTLED to setOf(LoanStatus.CLOSED),
        LoanStatus.WITHDRAWN to setOf(LoanStatus.UNWOUND),
    )

    private val TERMINAL: Set<LoanStatus> = setOf(LoanStatus.CLOSED, LoanStatus.WRITTEN_OFF, LoanStatus.UNWOUND)

    fun isAllowed(from: LoanStatus, to: LoanStatus): Boolean = ALLOWED[from].orEmpty().contains(to)

    fun isTerminal(status: LoanStatus): Boolean = status in TERMINAL

    fun requireAllowed(from: LoanStatus, to: LoanStatus) {
        check(from !in TERMINAL) { "Loan is terminal ($from) — no outgoing transitions" }
        require(isAllowed(from, to)) { "Transition from $from to $to is not allowed" }
    }
}

/** One recorded forbearance assessment (ADR-0215 D1): mandatory before bank termination on default. */
data class ForbearanceAssessment(val optionsEvaluated: String, val outcome: String, val rationale: String) {
    init {
        require(rationale.length >= MIN_RATIONALE_LENGTH) {
            "forbearance rationale must be at least $MIN_RATIONALE_LENGTH characters"
        }
    }

    companion object {
        const val MIN_RATIONALE_LENGTH = 10
    }
}

/** AnaCredit protection categories. */
enum class CollateralType { REAL_ESTATE, VEHICLE, SECURITIES, CASH_DEPOSIT, GUARANTEE, OTHER }

/**
 * Four-eyes decision state for a registered [Collateral] (ADR-0028 follow-up, issue #621). Mirrors
 * [ApplicationStatus]'s maker-checker shape: a registration is [PENDING] until a DIFFERENT principal
 * than the [Collateral.registeredBy] maker decides it via the shared `ApprovalResource`/`ApprovalStore`
 * (ADR-0155). Only [APPROVED] collateral is summed by `LendingService.applyCollateral` into the IFRS 9
 * LGD adjustment — a pending or rejected registration must never reduce a loan's ECL.
 */
enum class CollateralStatus { PENDING, APPROVED, REJECTED }

/**
 * A credit application moving through the four-eyes decision flow. [proposedBy] and [decidedBy] are the
 * **authenticated principals** (JWT subject) captured server-side at each step — never client-supplied —
 * and the officer who [proposedBy] cannot be the one who decides ([decidedBy]), enforced in the
 * application service (ADR-0028 D5, EBA/GL/2020/06).
 */
data class LoanApplication(
    val id: LoanApplicationId = LoanApplicationId.random(),
    val partyId: UUID,
    val requestedAmount: Money,
    val nominalAnnualRate: BigDecimal,
    /** ADR-0314 D5: fixed or floating, and if floating, how. Carried onto the [Loan] at booking. */
    val rateTerms: LoanRateTerms = LoanRateTerms.FIXED,
    val termPeriods: Int,
    val periodsPerYear: Int = 12,
    val method: AmortizationMethod = AmortizationMethod.ANNUITY,
    val firstDueDate: LocalDate,
    val status: OriginationState = OriginationState.SUBMITTED,
    val proposedBy: String,
    val decidedBy: String? = null,
    val decisionReason: String? = null,
    val createdAt: OffsetDateTime,
    val decidedAt: OffsetDateTime? = null,
    val jurisdiction: String? = null,
    val productType: String? = null,
    /**
     * ADR-0269 rule 3: which of the three credit shapes this application is, and therefore which
     * steps the customer walks. Defaults to UNSECURED — the only intake route that exists today —
     * so an existing caller keeps the behaviour it already had.
     */
    val productKind: CreditProductKind = CreditProductKind.UNSECURED,
    val packVersion: Int? = null,
    val verifiedIncomeMonthly: Money? = null,
    val existingDebtServiceMonthly: Money? = null,
    val existingDebtOutstanding: Money? = null,
    val ageYears: Int? = null,
    val residency: String? = null,
    val employmentTenureMonths: Int? = null,
    val decisionOutcome: String? = null,
    val decisionPriceBand: String? = null,
    val decisionReasons: String? = null,
    val decisionMatchedRules: String? = null,
    val policyVersions: String? = null,
    val decisionInputHash: String? = null,
    val decidedEngineAt: OffsetDateTime? = null,
    val decisionDsti: BigDecimal? = null,
    val decisionDti: BigDecimal? = null,
    /**
     * ADR-0211 D1/D6 + ADR-0214: the signature artefact's hash, recorded by the explicit sign
     * command (AWAITING_SIGNATURE → SIGNED). Null on every row that never passed that gate — the
     * column is additive and nullable (V27), and the evidence event of the transition carries the
     * same hash, so the audit chain can corroborate the stored value.
     */
    val signatureArtefactHash: String? = null,
    val catalogSnapshot: CatalogLoanSnapshot? = null,
    /** Bank-recorded receipt of the signature artefact from the explicit signing command. */
    val signatureRecordedAt: OffsetDateTime? = null,
    /** Set on the successor of an overturned decline review ([DeclineReview]); null on every other row. */
    val predecessorApplicationId: UUID? = null,
)

/** A live loan booked from an approved, disbursed application. */
data class Loan(
    val id: LoanId = LoanId.random(),
    val applicationId: LoanApplicationId,
    val partyId: UUID,
    val principal: Money,
    val nominalAnnualRate: BigDecimal,
    /** ADR-0314 D5. [nominalAnnualRate] is the rate currently applied; for FLOATING it is index + spread at the last reset. */
    val rateTerms: LoanRateTerms = LoanRateTerms.FIXED,
    val termPeriods: Int,
    val periodsPerYear: Int = 12,
    val method: AmortizationMethod,
    val firstDueDate: LocalDate,
    val status: LoanStatus = LoanStatus.ACTIVE,
    val disbursedAt: OffsetDateTime,
    val version: Long = 0,
    val createdAt: OffsetDateTime,
    val noticeEndsOn: LocalDate? = null,
    val terminatedBy: String? = null,
    val terminatedAt: OffsetDateTime? = null,
    /**
     * Human contract number ([LoanContractNumber], #11107). Null only on a loan not yet persisted —
     * the repository assigns it at creation and it never changes afterwards.
     */
    val contractNumber: String? = null,
    /**
     * The repayment allocation order of the catalog revision this loan was originated against
     * (ADR-0264), copied at booking and never re-read from the catalog. Null = none pinned, which
     * means [RepaymentAllocation.DEFAULT_ORDER].
     */
    val allocationOrder: List<RepaymentComponent>? = null,
    /** The signed product IR of that same revision, copied at booking; null = unknown, see [ProductIrPin]. */
    val productIr: ProductIrPin? = null,
    /**
     * True only for a loan that existed when V48 ran: the first debit of an untouched installment keeps
     * the earlier per-installment reference, because an earlier version may have debited under it without
     * storing a repayment. Owned by the database; the service never writes it.
     */
    val keepsEarlierDebitReference: Boolean = false,
)

/**
 * One row of a loan's contractual repayment schedule (persisted from libs `Amortization`).
 *
 * [interestAccrued] tracks accrual-basis interest recognition: the scheduled servicing pass recognizes
 * each installment's [interest] as income once its [dueDate] has arrived (IAS 1 accrual principle),
 * independent of when the cash repayment actually settles ([paid]). The flag makes that recognition
 * idempotent and keeps the cash repayment from double-counting interest income.
 *
 * [settledPrincipal] and [settledInterest] are what repayments have settled so far. [paid] holds
 * exactly when both equal the scheduled amounts; whatever is still owed is the outstanding part, never
 * [principal] or [interest] of an unpaid row.
 */
data class LoanInstallment(
    val id: UUID = UUID.randomUUID(),
    val loanId: LoanId,
    val number: Int,
    val dueDate: LocalDate,
    val openingBalance: Money,
    val principal: Money,
    val interest: Money,
    val payment: Money,
    val closingBalance: Money,
    val paid: Boolean = false,
    val paidAt: OffsetDateTime? = null,
    val interestAccrued: Boolean = false,
    val accruedAt: OffsetDateTime? = null,
    val settledPrincipal: Money = if (paid) principal else Money.zero(principal.currency.code),
    val settledInterest: Money = if (paid) interest else Money.zero(interest.currency.code),
) {
    // Functions, not properties: a property would become a field of the published schedule JSON.
    fun outstandingPrincipal(): Money = principal - settledPrincipal

    fun outstandingInterest(): Money = interest - settledInterest

    fun isPartlySettled(): Boolean = !paid && (settledPrincipal.isPositive() || settledInterest.isPositive())

    /** This row after [principalPart] and [interestPart] were settled at [at]; paid once nothing is left. */
    fun settle(principalPart: Money, interestPart: Money, at: OffsetDateTime): LoanInstallment {
        check(!paid) { "Installment $number is already paid" }
        val principalSettled = settledPrincipal + principalPart
        val interestSettled = settledInterest + interestPart
        check(principalSettled <= principal && interestSettled <= interest) {
            "Installment $number cannot be settled beyond its scheduled amounts"
        }
        val full = principalSettled == principal && interestSettled == interest
        return copy(
            settledPrincipal = principalSettled,
            settledInterest = interestSettled,
            paid = full,
            paidAt = if (full) at else null,
        )
    }
}

/**
 * Principal still owed: the opening balance of the first unpaid installment, less what later
 * installments paid out of turn and partial repayments have already taken off it.
 */
fun List<LoanInstallment>.outstandingPrincipal(currency: String): Money {
    val firstUnpaid = filter { !it.paid }.minByOrNull { it.number } ?: return Money.zero(currency)
    return filter { it.number >= firstUnpaid.number }
        .fold(firstUnpaid.openingBalance) { owed, row -> owed - row.settledPrincipal }
}

/** Outcome of one scheduled interest-accrual pass over the live book (servicing posting loop). */
data class AccrualOutcome(
    val asOf: LocalDate,
    val installmentsAccrued: Int,
    /** Journals booked: installments with positive interest (a zero-interest row is only flagged). */
    val journalsPosted: Int = 0,
    /** True when the batch cap stopped the pass with installments still due as of [asOf]. */
    val truncated: Boolean = false,
)

/**
 * Security registered against a loan. Four-eyes gated (ADR-0028 follow-up, issue #621): [registeredBy]
 * is the trusted maker (authenticated JWT subject, never client-supplied); the collateral is not usable
 * to reduce a loan's LGD in the IFRS 9 ECL calc until a DIFFERENT principal ([decidedBy]) approves it —
 * enforced in the application service, mirroring [LoanApplication]'s origination four-eyes flow.
 */
data class Collateral(
    val id: CollateralId = CollateralId.random(),
    val loanId: LoanId,
    val type: CollateralType,
    val description: String? = null,
    val marketValue: Money,
    val haircut: BigDecimal = BigDecimal.ZERO,
    val valuedAt: OffsetDateTime,
    val status: CollateralStatus = CollateralStatus.PENDING,
    val registeredBy: String,
    val decidedBy: String? = null,
    val decidedAt: OffsetDateTime? = null,
    val createdAt: OffsetDateTime,
    val releasedAt: OffsetDateTime? = null,
)

// --- Inbound requests -------------------------------------------------------------------------------

/**
 * Loan-application intake. Note there is **no `proposedBy`**: the maker's identity is taken from the
 * authenticated JWT subject server-side, never trusted from the request body (ADR-0028 D5).
 */
data class LoanApplicationRequest(
    val partyId: UUID,
    val requestedAmount: Money,
    val nominalAnnualRate: BigDecimal,
    val rateTerms: LoanRateTerms = LoanRateTerms.FIXED,
    val termPeriods: Int,
    val periodsPerYear: Int = 12,
    val method: AmortizationMethod = AmortizationMethod.ANNUITY,
    val firstDueDate: LocalDate,
    val jurisdiction: String? = null,
    val productType: String? = null,
    val verifiedIncomeMonthly: Money? = null,
    val existingDebtServiceMonthly: Money? = null,
    val existingDebtOutstanding: Money? = null,
    val ageYears: Int? = null,
    val residency: String? = null,
    val employmentTenureMonths: Int? = null,
    val catalogOfferingId: UUID? = null,
    val passportGrantId: UUID? = null,
    val passportMode: PassportMode? = null,
)

/**
 * Credit decision. Note there is **no `decidedBy`**: the checker's identity is taken from the
 * authenticated JWT subject server-side, so the four-eyes separation cannot be spoofed (ADR-0028 D5).
 */
data class DecisionRequest(val approve: Boolean, val reason: String? = null)

/**
 * Pre-disbursement withdrawal (ADR-0211 D1: any pre-DISBURSED state the graph permits → WITHDRAWN).
 * A statutory cooling-off withdrawal from a *concluded* contract is a different thing entirely — it
 * runs post-disbursement on the live loan (ADR-0215), never through this request.
 */
data class WithdrawApplicationRequest(val reason: String) {
    init {
        require(reason.length >= MIN_REASON_LENGTH) {
            "withdrawal reason must be at least $MIN_REASON_LENGTH characters"
        }
    }

    companion object {
        const val MIN_REASON_LENGTH = 10
    }
}

/**
 * Document submission for an application sitting in DOCS_REQUIRED (ADR-0211 D2): drives
 * DOCS_REQUIRED → ASSESSMENT through the same machine + claim + evidence chain as every other
 * transition, so a document-arrival is an auditable origination step, not a silent row update.
 */
data class SubmitDocumentsRequest(val reason: String? = null)

/**
 * Customer signature on the offered contract (ADR-0211 D1: AWAITING_SIGNATURE → SIGNED). The
 * [artefactHash] is the ADR-0214 evidence anchor of the signature artefact (rendered contract,
 * SCA reference) and is persisted on the application row (V27) — never a validate-and-discard.
 */
data class SignApplicationRequest(val artefactHash: String) {
    init {
        require(artefactHash.isNotBlank()) { "Signature artefact hash is required" }
        require(artefactHash.length <= MAX_ARTEFACT_HASH_LENGTH) {
            "Signature artefact hash must be at most $MAX_ARTEFACT_HASH_LENGTH characters"
        }
    }

    companion object {
        const val MAX_ARTEFACT_HASH_LENGTH = 64
    }
}

/**
 * Collateral registration intake. Note there is **no `registeredBy`**: the maker's identity is taken
 * from the authenticated JWT subject server-side, never trusted from the request body — same pattern
 * as [LoanApplicationRequest] (ADR-0028 follow-up, issue #621).
 */
data class CollateralRequest(
    val type: CollateralType,
    val description: String? = null,
    val marketValue: Money,
    val haircut: BigDecimal = BigDecimal.ZERO,
)

/**
 * Checker decision on a pending [Collateral] registration. Note there is **no `decidedBy`**: the
 * checker's identity is taken from the authenticated JWT subject server-side, so the four-eyes
 * separation cannot be spoofed — same pattern as [DecisionRequest] (ADR-0028 follow-up, issue #621).
 */
data class CollateralDecisionRequest(val approve: Boolean, val reason: String? = null)

/**
 * Terminal credit-loss event: the bank judges the loan's remaining exposure uncollectible and removes
 * it from the books (IFRS 9 Stage 3 → derecognition). [writtenOffBy] and [reason] are recorded for the
 * audit trail; the action is role-gated to credit-risk/compliance (ADR-0028 D5).
 */
data class WriteOffRequest(val writtenOffBy: String, val reason: String? = null)

/**
 * Loan restructuring/rescheduling (forbearance, ADR-0028 follow-up, issue #667/#668): the loan's
 * remaining UNPAID schedule is discarded and replaced with a new contractual repayment plan
 * generated from the outstanding balance at [newNominalAnnualRate] over [newTermPeriods], starting
 * [newFirstDueDate]. Already-paid installments are untouched — history is never rewritten.
 *
 * [principalForgiveness] is an optional debt-relief amount (default zero) deducted from the
 * outstanding balance before the new schedule is generated. When positive it is a genuine credit
 * loss, booked the same way a write-off is, just partial rather than full.
 *
 * There is **no `rescheduledBy`**: the acting principal is taken from the authenticated JWT subject
 * server-side, never trusted from the request body (same convention as [LoanApplicationRequest]).
 */
data class RescheduleRequest(
    val newNominalAnnualRate: BigDecimal,
    val newTermPeriods: Int,
    val newFirstDueDate: LocalDate,
    val principalForgiveness: Money,
    val reason: String? = null,
)

// --- Provisioning read model (IFRS 9) ---------------------------------------------------------------

/** A point-in-time IFRS 9 / arrears snapshot for one loan, computed from libs primitives. */
data class ProvisioningSnapshot(
    val loanId: LoanId,
    val asOf: LocalDate,
    val outstandingBalance: Money,
    val daysPastDue: Int,
    val bucket: DelinquencyBucket,
    val stage: Ifrs9Stage,
    val horizon: EclHorizon,
    val expectedCreditLoss: Money,
    /** The risk-parameter model that produced [expectedCreditLoss] (issue #8364) — flows onto the persisted record. */
    val modelVersion: String,
)

/**
 * A persisted IFRS 9 stage/ECL record for one loan for one reporting [period] (the scheduled
 * provisioning cycle, ADR-0028 Phase 3). One row per `(loanId, period)`: the prior period's row is the
 * baseline the next cycle's delta is computed against (see [ProvisioningRunOutcome]), never a full
 * re-post of the whole ECL.
 *
 * [period] is the reporting period key, `yyyy-MM` (calendar month) — a simple, sortable, unique-per-loan
 * string rather than a new date-truncation concept.
 */
data class LoanProvisioningRecord(
    // Durable/indexed key (ADR-0106) — UUIDv7, time-ordered.
    val id: UUID = Ids.newId(),
    val loanId: LoanId,
    val period: String,
    val asOf: LocalDate,
    val outstandingBalance: Money,
    val daysPastDue: Int,
    val bucket: DelinquencyBucket,
    val stage: Ifrs9Stage,
    val expectedCreditLoss: Money,
    val createdAt: OffsetDateTime,
    /**
     * The risk-parameter model version that produced this row's ECL (issue #8364) — the audit
     * trail half of PD/LGD governance: any parameter change ships with a new version string in
     * the same commit, so the persisted history shows exactly which periods were provisioned
     * under which parameter set.
     */
    val modelVersion: String,
)

/** Outcome of one scheduled IFRS 9 provisioning pass over the live book. */
data class ProvisioningRunOutcome(val period: String, val loansAssessed: Int, val journalsQueued: Int)
