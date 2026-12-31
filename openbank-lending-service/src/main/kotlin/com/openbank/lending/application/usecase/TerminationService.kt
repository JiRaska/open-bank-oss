// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.`in`.TerminateLoanUseCase
import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.CollateralRepository
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerPostResult
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LedgerReceipt
import com.openbank.lending.application.port.out.LendingOutboxMessage
import com.openbank.lending.application.port.out.LoanApplicationRepository
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.domain.model.ForbearanceAssessment
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanExit
import com.openbank.lending.domain.model.LoanExitKind
import com.openbank.lending.domain.model.LoanExitPart
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.LoanTerminationPolicy
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.lending.infrastructure.compliance.CompliancePackGuard
import com.openbank.lending.infrastructure.persistence.entity.SettlementQuoteEntity
import com.openbank.lending.infrastructure.persistence.repository.SettlementQuoteRepository
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import com.openbank.libs.lending.Amortization
import com.openbank.libs.lending.Delinquency
import com.openbank.libs.lending.Settlement
import com.openbank.libs.lending.SettlementQuote
import com.openbank.libs.lending.compliance.TerminationGround
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.product.ir.RepaymentComponent
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.asUni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

private const val FALLBACK_DPD_THRESHOLD = 90

/**
 * Termination and early-exit lifecycle (ADR-0215). Transitions are guarded by
 * [LoanTerminationPolicy]; every one emits a `credit.loan.transition` evidence event
 * into the outbox in the same transaction (ADR-0214), and collateral is released with
 * the terminal closure (D5). Grounds, notice periods and compensation caps come only
 * from the pinned pack — no pack, no programmatic termination (fail-closed, D5).
 */
@Suppress("LongParameterList", "TooManyFunctions")
@ApplicationScoped
class TerminationService(
    private val loans: LoanRepository,
    private val applications: LoanApplicationRepository,
    private val installments: InstallmentRepository,
    private val collateral: CollateralRepository,
    private val ledger: LedgerPostingPort,
    private val events: LoanEventEmitter,
    private val complianceGuard: CompliancePackGuard,
    private val quotes: SettlementQuoteRepository,
    private val clock: Clock,
    private val provisioning: com.openbank.lending.application.port.out.ProvisioningRepository,
) : TerminateLoanUseCase {

    @Inject
    lateinit var repayments: LoanRepaymentRepository

    @Inject
    lateinit var accruals: AccrualProgressPort

    @Inject
    lateinit var cash: WithdrawalCashCollector

    @Inject
    lateinit var meters: MeterRegistry

    private val log = Logger.getLogger(TerminationService::class.java)

    override fun requestSettlementQuote(loanId: LoanId, actor: String): Uni<SettlementQuote> =
        withLoanQuote(loanId) { loan ->
            LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.EARLY_REPAYMENT_REQUESTED)
            repayments.refuseWhileInProgress(loan.id).flatMap { installments.findByLoan(loan.id) }.flatMap { rows ->
                val paidThrough = rows.filter { it.paid }.maxOfOrNull { it.number } ?: 0
                val schedule = Amortization.schedule(
                    principal = loan.principal,
                    nominalAnnualRate = loan.nominalAnnualRate,
                    termPeriods = loan.termPeriods,
                    periodsPerYear = loan.periodsPerYear,
                    firstDueDate = loan.firstDueDate,
                )
                packFor(loan).flatMap { pack ->
                    val cap = pack?.pack?.earlyRepaymentCompensationCap
                    fun quoteWith(credit: Money?) = Settlement.quote(
                        schedule = schedule,
                        paidThroughInstallment = paidThrough,
                        asOf = LocalDate.now(clock),
                        contractualCompensationRate = cap ?: BigDecimal.ZERO,
                        legalCompensationCap = cap,
                        unappliedCredit = credit,
                    )
                    // The schedule math counts whole installments; what was paid on the next ones is credit.
                    // Paid interest is credit against interest only: it never reduced the principal owed.
                    val settled = partlySettled(loan, rows, paidThrough)
                    val interestCredit = minOf(settled.interest, quoteWith(null).accruedInterest)
                    val scheduled = quoteWith(settled.principal + interestCredit)
                    // Principal already repaid on the next installments is not repaid early: no fee on it.
                    val charged = Settlement.earlyRepaymentCompensation(
                        principal = scheduled.outstandingPrincipal - settled.principal,
                        contractualCompensationRate = cap ?: BigDecimal.ZERO,
                        legalCompensationCap = cap,
                    )
                    val quote = scheduled.copy(
                        compensation = charged,
                        total = scheduled.total - scheduled.compensation + charged,
                    )
                    val entity = SettlementQuoteEntity().apply {
                        id = com.openbank.libs.domain.identifiers.Ids.newId()
                        this.loanId = loan.id.value
                        asOfDate = quote.asOfDate
                        validUntil = quote.validUntil
                        outstandingPrincipal = quote.outstandingPrincipal.amount
                        accruedInterest = quote.accruedInterest.amount
                        compensation = quote.compensation.amount
                        unappliedCredit = quote.unappliedCredit.amount
                        unappliedCreditInterest = interestCredit.amount
                        total = quote.total.amount
                        currency = quote.total.currency.code
                        createdAt = OffsetDateTime.now(clock)
                    }
                    persistQuote(entity).flatMap {
                        transitionLoan(
                            loan,
                            LoanStatus.EARLY_REPAYMENT_REQUESTED,
                            actor,
                            "early repayment requested",
                        )
                    }.flatMap { requested ->
                        transitionLoan(
                            requested,
                            LoanStatus.SETTLEMENT_QUOTED,
                            actor,
                            "settlement quote issued (valid until ${quote.validUntil})",
                        )
                    }.map { quote }
                }
            }
        }

    /**
     * Settlement and withdrawal run in the steps of a repayment ([LoanRepaymentService]):
     *
     *  1. under the loan lock, decide the amounts and COMMIT them with their references ([LoanExit]);
     *  2. outside any transaction, post them;
     *  3. under the loan lock again, close the loan and complete the intent in one transaction.
     *
     * A failure in step 2 or 3 leaves the exit open. Repeating the request replays the committed amounts and
     * decides nothing again, neither the quote's validity nor the cooling-off window. Until then
     * [refuseWhileFrozen] keeps everything else that could change what is owed away from the loan.
     */
    override fun settle(loanId: LoanId, actor: String): Uni<Loan> =
        exit(loanId, LoanExitKind.SETTLEMENT) { loan -> decideSettlement(loan, actor) }

    override fun withdraw(loanId: LoanId, actor: String): Uni<Loan> =
        exit(loanId, LoanExitKind.WITHDRAWAL) { loan -> decideWithdrawal(loan, actor) }

    /** Carries an open exit on from where it stopped, exactly as its caller's retry would. */
    fun resume(exit: LoanExit): Uni<Loan> = finish(exit, decidedNow = false)

    /** [decidedNow] is true only in the call that wrote the intent, so nobody should have posted it before. */
    private fun finish(exit: LoanExit, decidedNow: Boolean): Uni<Loan> = finishAccruals(exit).flatMap {
        withTaint(exit.synthetic) {
            loans.findById(exit.loanId)
                .map { checkNotNull(it) { "Loan ${exit.loanId.value} disappeared" } }
                .flatMap { loan -> collectCash(loan, exit).flatMap { postExit(loan, exit, decidedNow) } }
                .flatMap { completeExit(exit) }
        }
    }.onFailure().transform { failure ->
        log.warnf(failure, "%s of loan %s is not complete; it stays open for a retry", exit.kind, exit.loanId.value)
        LoanExitIncompleteException(exit.kind, failure)
    }

    /**
     * Finishes every accrual that has already begun, before the exit can complete: afterwards the accrual
     * pass no longer takes the loan up. None can begin any more, because the exit is open. A withdrawal
     * counts those accruals as recognized when it decides the charge; a settlement's quote is independent
     * of them, and still must not close the loan over an unfinished intent. Never synthetic, whatever the
     * exit is: the pass began them, and an accrual begun by a repayment comes with a pending repayment,
     * which refuses the exit.
     */
    private fun finishAccruals(exit: LoanExit): Uni<Unit> =
        withTaint(synthetic = false) { accruals.finishAccruals(exit.loanId, ledger, clock) }

    /**
     * Runs [work] with the stored origin, for an exit that of the request that decided it, whoever retries it, so
     * that calls to other services carry it. The ledger binds a reference to it and refuses the other one.
     */
    private fun <T> withTaint(synthetic: Boolean, work: () -> Uni<T>): Uni<T> = Uni.createFrom().deferred {
        CoroutineScope(Dispatchers.Unconfined).async {
            SyntheticTaintKafkaRail.withTaint(synthetic) { work().awaitSuspending() }
        }.asUni()
    }

    /** Before any posting: a withdrawal that has not got the money back leaves the books as they were. */
    private fun collectCash(loan: Loan, exit: LoanExit): Uni<Unit> = if (exit.kind == LoanExitKind.WITHDRAWAL) {
        cash.collect(loan, exit)
    } else {
        Uni.createFrom().item(Unit)
    }

    private fun exit(loanId: LoanId, kind: LoanExitKind, decide: (Loan) -> Uni<LoanExit>): Uni<Loan> =
        loans.withLocked(loanId) { found ->
            val loan = found ?: throw IllegalArgumentException("Loan not found: $loanId")
            repayments.findOpenExit(loanId).flatMap { open ->
                if (open?.kind == kind) {
                    Uni.createFrom().item(open to false)
                } else {
                    repayments.refuseWhileInProgress(loanId).flatMap { decide(loan) }
                        .flatMap { repayments.startExit(it) }.map { it to true }
                }
            }
        }.flatMap { (exit, decidedNow) -> finish(exit, decidedNow) }

    private fun decideSettlement(loan: Loan, actor: String): Uni<LoanExit> {
        LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.SETTLED)
        return latestQuote(loan.id).flatMap { quote ->
            requireNotNull(quote) { "No settlement quote for loan ${loan.id.value}" }
            require(quote.settledAt == null) { "Quote ${quote.id} is already settled" }
            require(!LocalDate.now(clock).isAfter(quote.validUntil)) {
                "Settlement quote ${quote.id} expired on ${quote.validUntil} — request a new one (ADR-0215 D2)"
            }
            val currency = quote.currency
            // Repayments made on the quoted loan already posted their part of it.
            repayments.settledAfter(loan.id, quote.createdAt).map { repaid ->
                val left = Money.of(quote.total, currency) - Money.of(quote.compensation, currency) -
                    alreadyPosted(quote, repaid)
                newExit(
                    loan,
                    LoanExitKind.SETTLEMENT,
                    quote.id,
                    principal = LoanExitPart(left, "settle-${quote.id}-principal"),
                    charge = LoanExitPart(compensationAfter(quote, repaid), "settle-${quote.id}-compensation"),
                    actor = actor,
                )
            }
        }
    }

    private fun decideWithdrawal(loan: Loan, actor: String): Uni<LoanExit> {
        LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.WITHDRAWN)
        return packFor(loan).flatMap { pack ->
            val coolingOff = pack?.pack?.coolingOffDays
                ?: error(
                    "no active compliance pack for ${loan.id.value} — withdrawal window unverifiable (fail-closed)",
                )
            val deadline = loan.disbursedAt.toLocalDate().plusDays(coolingOff.toLong())
            require(!LocalDate.now(clock).isAfter(deadline)) {
                "cooling-off window of $coolingOff days closed on $deadline (ADR-0215 D4)"
            }
            // Intents before rows: an accrual that completes in between is then in both, never in neither.
            accruals.findUnfinished(loan.id).flatMap { begun ->
                installments.findByLoan(loan.id).map { rows ->
                    val accruing = begun.map { it.installmentId }.toSet()
                    val (outstanding, dayInterest) = owedOnWithdrawal(loan, rows, accruing)
                    newExit(
                        loan,
                        LoanExitKind.WITHDRAWAL,
                        quoteId = null,
                        principal = LoanExitPart(outstanding, "withdraw-${loan.id.value}"),
                        charge = LoanExitPart(dayInterest, "withdraw-interest-${loan.id.value}"),
                        actor = actor,
                    )
                }
            }
        }
    }

    /**
     * The outstanding principal, and the interest for the days drawn that is not recognized yet. The interest of
     * the [accruing] installments counts as recognized: the ledger may hold it, and [finishAccruals] ends it.
     */
    private fun owedOnWithdrawal(loan: Loan, rows: List<LoanInstallment>, accruing: Set<UUID>): Pair<Money, Money> {
        val paidThrough = rows.filter { it.paid }.maxOfOrNull { it.number } ?: 0
        val schedule = Amortization.schedule(
            principal = loan.principal,
            nominalAnnualRate = loan.nominalAnnualRate,
            termPeriods = loan.termPeriods,
            periodsPerYear = loan.periodsPerYear,
            firstDueDate = loan.firstDueDate,
        )
        val scheduled = if (paidThrough == 0) {
            schedule.installments.first().openingBalance
        } else {
            schedule.balanceAfter(paidThrough)
        }
        val zero = Money.zero(loan.principal.currency.code)
        val open = rows.filter { !it.paid && it.number > paidThrough }
        val outstanding = open.fold(scheduled) { owed, row -> owed - row.settledPrincipal }
        val drawnInterest = Settlement.withdrawalInterest(
            scheduled,
            loan.nominalAnnualRate,
            loan.disbursedAt.toLocalDate(),
            LocalDate.now(clock),
        )
        // Income these installments already accrued is not recognized a second time.
        val recognized = open.filter { it.interestAccrued || it.id in accruing }
        val accrued = recognized.fold(zero) { sum, row -> sum + row.interest }
        return outstanding to (if (drawnInterest > accrued) drawnInterest - accrued else zero)
    }

    private fun newExit(
        loan: Loan,
        kind: LoanExitKind,
        quoteId: UUID?,
        principal: LoanExitPart,
        charge: LoanExitPart,
        actor: String,
    ): LoanExit {
        fun LoanExitPart.orNothing() =
            if (amount.isPositive()) this else copy(amount = Money.zero(amount.currency.code))
        return LoanExit(
            loanId = loan.id,
            kind = kind,
            quoteId = quoteId,
            principal = principal.orNothing(),
            charge = charge.orNothing(),
            businessDate = AccountingClock.bank(clock).today(),
            requestedBy = actor,
            requestedAt = OffsetDateTime.now(clock),
            synthetic = SyntheticTaintKafkaRail.currentlyTainted(),
        )
    }

    private fun postExit(loan: Loan, exit: LoanExit, decidedNow: Boolean): Uni<Unit> {
        val (principalKind, chargeKind) = when (exit.kind) {
            LoanExitKind.SETTLEMENT -> PostingKind.SETTLEMENT to PostingKind.EARLY_REPAYMENT_COMPENSATION
            LoanExitKind.WITHDRAWAL -> PostingKind.WITHDRAWAL_UNWIND to PostingKind.INTEREST_ACCRUAL
        }
        fun post(part: LoanExitPart, kind: PostingKind): Uni<Unit> =
            postPart(loan, exit, part, kind) { reportEarlierJournal(exit, part, it, decidedNow) }
        val posted = post(exit.principal, principalKind).flatMap { post(exit.charge, chargeKind) }
        if (exit.kind != LoanExitKind.WITHDRAWAL) return posted
        // The day interest was collected with the principal, so its receivable is settled at once.
        val collected = exit.charge.copy(postingReference = "withdraw-interest-cash-${loan.id.value}")
        return posted.flatMap { post(collected, PostingKind.INTEREST_SETTLEMENT) }
    }

    private fun postPart(
        loan: Loan,
        exit: LoanExit,
        part: LoanExitPart,
        kind: PostingKind,
        onAnswer: (LedgerReceipt) -> Unit,
    ): Uni<Unit> = if (part.amount.isZero()) {
        Uni.createFrom().item(Unit)
    } else {
        ledger.postForReceipt(
            LedgerPosting(
                part.postingReference,
                loan.partyId,
                part.amount,
                kind,
                // Booked into the open day even when a retry comes later; the value date stays the request's.
                accountingDate = AccountingClock.bank(clock).today(),
                valueDate = exit.businessDate,
            ),
        ).map { onAnswer(it) }
    }

    /**
     * Makes a journal visible that this exit did not book: an attempt of the version before [LoanExit] left no
     * record, and the ledger answers its reference with the old journal. Another amount is always worth a look,
     * on any attempt, because every attempt of one exit sends the same. The same amount is reported only on the
     * first attempt, where it is usually harmless: the ledger client retries a lost answer by itself, and a
     * second pod may have joined and posted first.
     */
    private fun reportEarlierJournal(exit: LoanExit, part: LoanExitPart, receipt: LedgerReceipt, decidedNow: Boolean) {
        val booked = receipt.booked
        val amount = when {
            booked == null -> "unknown"
            booked.currency == part.amount.currency && booked.amount.compareTo(part.amount.amount) == 0 -> "same"
            else -> "different"
        }
        val unexpectedReplay = decidedNow && receipt.result == LedgerPostResult.REPLAYED
        if (!unexpectedReplay && amount != "different") return
        log.warnf(
            "The ledger already held a journal under %s of loan %s; its amount is: %s",
            part.postingReference,
            exit.loanId.value,
            amount,
        )
        meters.counter("openbank.lending.exit.earlier.journal", "service", "lending", "amount", amount).increment()
    }

    private fun completeExit(exit: LoanExit): Uni<Loan> = loans.withLocked(exit.loanId) { found ->
        val loan = checkNotNull(found) { "Loan ${exit.loanId.value} disappeared" }
        // First: the database lets nobody change the loan while the exit is open.
        repayments.completeExit(exit.loanId, OffsetDateTime.now(clock)).flatMap { changed ->
            when {
                // A concurrent request finished it.
                changed == 0 -> Uni.createFrom().item(loan)
                exit.kind == LoanExitKind.SETTLEMENT -> closeSettled(loan, exit)
                else -> unwind(loan, exit)
            }
        }
    }

    private fun closeSettled(loan: Loan, exit: LoanExit): Uni<Loan> {
        val quoteId = checkNotNull(exit.quoteId) { "A settlement has a quote" }
        val actor = exit.requestedBy
        return quotes.markSettled(quoteId, OffsetDateTime.now(clock)).flatMap {
            transitionLoan(loan, LoanStatus.SETTLED, actor, "settlement received against quote $quoteId")
        }.flatMap { settled ->
            transitionLoan(settled, LoanStatus.CLOSED, actor, "loan closed by early settlement")
        }.flatMap { closed -> leaveBook(closed) }
    }

    private fun unwind(loan: Loan, exit: LoanExit): Uni<Loan> {
        val actor = exit.requestedBy
        return transitionLoan(loan, LoanStatus.WITHDRAWN, actor, "statutory withdrawal within cooling-off")
            .flatMap { transitionLoan(it, LoanStatus.UNWOUND, actor, "contract unwound (ADR-0215 D4)") }
            .flatMap { unwound -> emitDomainEvent(unwound, "loan.withdrawn").flatMap { leaveBook(unwound) } }
    }

    private fun leaveBook(loan: Loan): Uni<Loan> = releaseCollateral(loan)
        .flatMap { events.emitExposureFact(loan, LoanExposureChange.Ended, clock.instant()) }
        .map { loan }

    override fun markDelinquent(loanId: LoanId, actor: String): Uni<Loan> = withLoan(loanId) { loan ->
        LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.DELINQUENT)
        val dpd = daysPastDue(loan.id)
        require(dpd > 0) { "no past-due installment — cannot mark DELINQUENT" }
        transitionLoan(loan, LoanStatus.DELINQUENT, actor, "oldest unpaid installment is $dpd days past due")
    }

    override fun markDefaulted(loanId: LoanId, actor: String): Uni<Loan> = withLoan(loanId) { loan ->
        LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.DEFAULTED)
        val dpd = daysPastDue(loan.id)
        packFor(loan).flatMap { pack ->
            val threshold = pack?.pack?.terminationRules?.defaultDpdThreshold ?: FALLBACK_DPD_THRESHOLD
            require(Delinquency.isDefaulted(dpd, threshold)) {
                "DPD $dpd does not cross the CRR Art. 178 threshold of $threshold"
            }
            transitionLoan(loan, LoanStatus.DEFAULTED, actor, "defaulted at $dpd DPD (threshold $threshold)")
        }
    }

    override fun recordForbearance(loanId: LoanId, assessment: ForbearanceAssessment, actor: String): Uni<Loan> =
        withLoan(loanId) { loan ->
            LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.FORBEARANCE_ASSESSED)
            transitionLoan(
                loan,
                LoanStatus.FORBEARANCE_ASSESSED,
                actor,
                "forbearance assessed: ${assessment.outcome} (${assessment.optionsEvaluated})",
            )
        }

    override fun proposeTermination(loanId: LoanId, ground: String, actor: String): Uni<Loan> =
        withLoan(loanId) { loan ->
            require(loan.status == LoanStatus.FORBEARANCE_ASSESSED) {
                "termination requires a recorded forbearance assessment first: ${loan.status}"
            }
            require(actor.isNotBlank()) { "maker identity is required" }
            packFor(loan).flatMap { pack ->
                val rules = pack?.pack?.terminationRules
                    ?: error(
                        "no active compliance pack — termination grounds unverifiable (fail-closed, ADR-0215 D5)",
                    )
                val permitted = rules.permittedGrounds.map { it.name }
                val groundEnum = TerminationGround.entries.firstOrNull { it.name == ground }
                require(groundEnum != null && groundEnum.name in permitted) {
                    "ground '$ground' is not permitted by the pinned pack (allowed: $permitted)"
                }
                loans.update(
                    loan.copy(
                        terminatedBy = actor,
                        terminatedAt = OffsetDateTime.now(clock),
                    ),
                ).call { _ ->
                    events.emit(loanEvidence(loan, loan.status, loan.status, actor, "termination proposed: $ground"))
                }
            }
        }

    override fun decideTermination(loanId: LoanId, approve: Boolean, actor: String): Uni<Loan> =
        withLoan(loanId) { loan ->
            val maker = loan.terminatedBy
                ?: error("no termination proposal for loan ${loan.id.value}")
            check(actor != maker) {
                "four-eyes violation: termination checker must differ from maker '$maker'"
            }
            if (!approve) {
                loans.update(loan.copy(terminatedBy = null, terminatedAt = null))
            } else {
                packFor(loan).flatMap { pack ->
                    val noticeDays = pack?.pack?.terminationRules?.noticePeriodDays
                        ?: error("no active compliance pack — notice period unknown (fail-closed)")
                    val noticed = loan.copy(noticeEndsOn = LocalDate.now(clock).plusDays(noticeDays.toLong()))
                    LoanTerminationPolicy.requireAllowed(noticed.status, LoanStatus.TERMINATION_NOTICED)
                    transitionLoan(
                        noticed,
                        LoanStatus.TERMINATION_NOTICED,
                        actor,
                        "termination noticed, notice period $noticeDays days",
                    )
                }
            }
        }

    override fun accelerate(loanId: LoanId, actor: String): Uni<Loan> = withLoan(loanId) { loan ->
        LoanTerminationPolicy.requireAllowed(loan.status, LoanStatus.ACCELERATED)
        val noticeEndsOn = loan.noticeEndsOn
            ?: error("no termination notice for loan ${loan.id.value}")
        require(!LocalDate.now(clock).isBefore(noticeEndsOn)) {
            "notice period ends $noticeEndsOn — acceleration is not yet lawful (ADR-0215 D1)"
        }
        transitionLoan(loan, LoanStatus.ACCELERATED, actor, "accelerated after notice elapsed")
            .flatMap { accelerated -> emitDomainEvent(accelerated, "loan.accelerated").map { accelerated } }
    }

    override fun latestQuote(loanId: LoanId): Uni<SettlementQuoteEntity?> = quotes.findLatestUnsettled(loanId.value)

    // --- helpers -----------------------------------------------------------------------------------

    private fun withLoanQuote(loanId: LoanId, block: (Loan) -> Uni<SettlementQuote>): Uni<SettlementQuote> =
        loans.withLocked(loanId) { loan ->
            loan?.let { repayments.refuseWhileFrozen(it.id).flatMap { _ -> block(loan) } }
                ?: Uni.createFrom().failure(IllegalArgumentException("Loan not found: $loanId"))
        }

    private fun withLoan(loanId: LoanId, block: (Loan) -> Uni<Loan>): Uni<Loan> = loans.withLocked(loanId) { loan ->
        loan?.let { repayments.refuseWhileFrozen(it.id).flatMap { _ -> block(loan) } }
            ?: Uni.createFrom().failure(IllegalArgumentException("Loan not found: $loanId"))
    }

    private fun packFor(loan: Loan) = applications.findById(loan.applicationId).map { application ->
        application?.let {
            complianceGuard.resolveOriginationPack(it.jurisdiction, it.productType)
        }
    }

    private fun partlySettled(loan: Loan, rows: List<LoanInstallment>, paidThrough: Int): SettledAmounts {
        val zero = Money.zero(loan.principal.currency.code)
        return rows.filter { !it.paid && it.number > paidThrough }.fold(SettledAmounts(zero, zero)) { credit, row ->
            SettledAmounts(credit.principal + row.settledPrincipal, credit.interest + row.settledInterest)
        }
    }

    /**
     * What repayments made after [quote] took off its amounts. Interest counts only up to the interest the
     * quote still asks for: any more was owed besides the quote and must not reduce the principal posted.
     * The quoted day interest that is still unpaid is posted to Loans Receivable together with the principal.
     */
    private fun alreadyPosted(quote: SettlementQuoteEntity, repaid: Map<RepaymentComponent, BigDecimal>): Money {
        val quotedInterest = quote.accruedInterest - quote.unappliedCreditInterest
        val interest = minOf(repaid[RepaymentComponent.INTEREST] ?: BigDecimal.ZERO, quotedInterest)
        return Money.of((repaid[RepaymentComponent.PRINCIPAL] ?: BigDecimal.ZERO) + interest, quote.currency)
    }

    /**
     * The quoted compensation, lowered in proportion when principal was repaid after [quote]: that part is no
     * longer repaid early, so charging for it would exceed the legal cap. Never more than was quoted.
     */
    private fun compensationAfter(quote: SettlementQuoteEntity, repaid: Map<RepaymentComponent, BigDecimal>): Money {
        val since = repaid[RepaymentComponent.PRINCIPAL] ?: BigDecimal.ZERO
        val charged = quote.outstandingPrincipal - (quote.unappliedCredit - quote.unappliedCreditInterest)
        if (since.signum() == 0 || charged.signum() <= 0) return Money.of(quote.compensation, quote.currency)
        val left = (charged - since).max(BigDecimal.ZERO)
        val scale = CurrencyCode.of(quote.currency).defaultFractionDigits // not the column's scale
        return Money.of((quote.compensation * left).divide(charged, scale, RoundingMode.DOWN), quote.currency)
    }

    private fun daysPastDue(loanId: LoanId): Int {
        val rows = installments.findByLoan(loanId).await().indefinitely()
        val oldestUnpaid = rows.filter { !it.paid }.minOfOrNull { it.dueDate }
        return Delinquency.daysPastDue(oldestUnpaid, LocalDate.now(clock))
    }

    private fun transitionLoan(loan: Loan, to: LoanStatus, actor: String, reason: String): Uni<Loan> {
        LoanTerminationPolicy.requireAllowed(loan.status, to)
        val release = if (to in setOf(LoanStatus.SETTLED, LoanStatus.UNWOUND)) {
            provisioning.releaseAllowance(loan, events, LocalDate.now(clock))
        } else {
            Uni.createFrom().item(Unit)
        }
        return release.flatMap { loans.update(loan.copy(status = to)) }
            .call { updated -> events.emit(loanEvidence(loan, loan.status, to, actor, reason)) }
    }

    private fun loanEvidence(
        loan: Loan,
        from: LoanStatus,
        to: LoanStatus,
        actor: String,
        reason: String,
    ): LendingOutboxMessage {
        val id = loan.id.value
        val payload = buildString {
            append("""{"eventType":"credit.loan.transition",""")
            append(""""aggregateType":"LOAN",""")
            append(""""aggregateId":"$id",""")
            append(""""loanId":"$id",""")
            append(""""partyId":"${loan.partyId}",""")
            append(""""fromState":"${from.name}",""")
            append(""""toState":"${to.name}",""")
            append(""""actorId":"$actor",""")
            append(""""reason":"${reason.replace("\"", "'")}",""")
            append(""""occurredAt":"${clock.instant()}",""")
            append(""""correlationId":"$id",""")
            append(""""sourceService":"lending"}""")
        }
        return LendingOutboxMessage(aggregateId = id, eventType = "credit.loan.transition", payload = payload)
    }

    /**
     * `loan.withdrawn` and `loan.accelerated`, the two event types this helper is parameterised
     * over. Both land on `openbank.lending.events`, which audit-service consumes.
     *
     * Issue #3994/#5256: the payload carries `sourceService` so `AuditConsumer` attributes the row
     * from the producer's own claim ([AttributionSource.EVENT]) rather than falling through to its
     * topic-derived table — a silent, successful default that is only visible by grouping
     * `audit_entries` on a live database. PR #5399 swept this module's other nine event types and
     * missed these two, because they are the only ones built by a shared, parameterised helper
     * rather than by a per-event payload builder.
     *
     * The value is `"lending"`, not `"lending-service"`: every other event type in this module
     * already self-reports `"lending"`, and one producer reporting two different names for itself
     * splits its own attribution. `eventType` is the caller's [type] verbatim — this module's
     * discriminators are dotted lowercase (`loan.withdrawn`), matching the `ce-type` header the
     * outbox already publishes, so it deliberately does NOT take the fleet's SCREAMING_SNAKE form.
     */
    private fun emitDomainEvent(loan: Loan, type: String): Uni<Unit> = events.emit(
        LendingOutboxMessage(
            aggregateId = loan.id.value,
            eventType = type,
            payload = """{"eventType":"$type","aggregateType":"LOAN","aggregateId":"${loan.id.value}",""" +
                """"loanId":"${loan.id.value}","partyId":"${loan.partyId}",""" +
                """"occurredAt":"${clock.instant()}","sourceService":"lending"}""",
        ),
    )

    private fun releaseCollateral(loan: Loan): Uni<Unit> = collateral.findByLoan(loan.id).flatMap { items ->
        val now = OffsetDateTime.now(clock)
        val releases = items
            .filter { it.releasedAt == null }
            .map { item -> collateral.update(item.copy(releasedAt = now)).replaceWith(Unit) }
        if (releases.isEmpty()) {
            Uni.createFrom().item(Unit)
        } else {
            Uni.join().all(releases).andFailFast().replaceWith(Unit)
        }
    }

    private fun persistQuote(entity: SettlementQuoteEntity): Uni<SettlementQuoteEntity> = quotes.save(entity)
}
