// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.`in`.RepayLoanUseCase
import com.openbank.lending.application.port.`in`.RepaymentResult
import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.BorrowerAccountLookupPort
import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.BorrowerDebitOutcome
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LedgerPosting
import com.openbank.lending.application.port.out.LedgerPostingPort
import com.openbank.lending.application.port.out.LoanEventEmitter
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.PostingKind
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.domain.model.AllocatedComponent
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.RepaymentAllocation
import com.openbank.lending.domain.model.RepaymentExceedsDueException
import com.openbank.lending.domain.model.RepaymentLine
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.product.ir.RepaymentComponent
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Loan repayment (ADR-0264 phase D), for an amount and for one whole installment. Both run the same steps:
 *
 *  1. under the loan lock, decide the split and COMMIT it with all its references;
 *  2. outside any transaction: recognize the due interest that is not accrued yet, debit the borrower, post
 *     each line of the split;
 *  3. under the loan lock again, settle the schedule and complete the receipt in one transaction.
 *
 * A failure in step 2 or 3 leaves the repayment PENDING. Repeating the request replays the committed
 * references and never decides anything again, and until then no other operation may settle or
 * derecognize the loan ([refuseWhileInProgress]).
 */
@ApplicationScoped
@Suppress("LongParameterList", "TooManyFunctions")
class LoanRepaymentService(
    private val loans: LoanRepository,
    private val installments: InstallmentRepository,
    private val repayments: LoanRepaymentRepository,
    private val accrualProgress: AccrualProgressPort,
    private val ledger: LedgerPostingPort,
    private val borrowerAccounts: BorrowerAccountLookupPort,
    private val borrowerCredit: BorrowerCreditPort,
    private val events: LoanEventEmitter,
    private val provisioning: ProvisioningRepository,
    private val clock: Clock,
    private val shadow: RepaymentShadowCapture,
) : RepayLoanUseCase {

    private val log = Logger.getLogger(LoanRepaymentService::class.java)

    override fun repay(
        loanId: LoanId,
        amount: Money,
        idempotencyKey: String,
        requestedBy: String,
    ): Uni<RepaymentResult> {
        require(amount.isPositive()) { "Repayment amount must be positive" }
        require(idempotencyKey.length <= MAX_KEY_LENGTH) {
            "Idempotency-Key must be at most $MAX_KEY_LENGTH characters"
        }
        var refused: RepaymentShadowInput? = null
        return loans.withLocked(loanId) { found ->
            val loan = found ?: throw NoSuchElementException("Loan not found: ${loanId.value}")
            require(amount.currency == loan.principal.currency) {
                "Repayment currency must be the loan's, ${loan.principal.currency.code}"
            }
            repayments.findByKey(loanId, RepaymentSource.AMOUNT, idempotencyKey).flatMap { earlier ->
                if (earlier != null) {
                    if (earlier.amount != amount) throw IdempotencyKeyReusedException()
                    val replayed = earlier.status == RepaymentStatus.COMPLETED
                    Uni.createFrom().item(RepaymentResult(earlier, replayed))
                } else {
                    requireRepayable(loan)
                    repayments.refuseWhileInProgress(loanId)
                        .flatMap { installments.findByLoan(loanId) }
                        .flatMap { schedule ->
                            val today = AccountingClock.bank(clock).today()
                            val intent = try {
                                split(loan, schedule, amount, idempotencyKey, requestedBy, today)
                            } catch (e: LoanRepaymentRefusedException) {
                                refused = shadow.refusal(loan, schedule, amount, idempotencyKey, today)
                                throw e
                            }
                            repayments.create(intent).call { saved -> shadow.committed(loan, saved, schedule) }
                        }
                        .map { RepaymentResult(it, replayed = false) }
                }
            }
        }
            // Only once the locked transaction has rolled back: the refusal itself still writes nothing.
            .onFailure(LoanRepaymentRefusedException::class.java).call { _ -> shadow.refused(refused) }
            .flatMap { intent -> finish(intent.repayment).map { intent.copy(repayment = it) } }
    }

    override fun repayInstallment(loanId: LoanId, installmentId: UUID, requestedBy: String): Uni<LoanInstallment> =
        loans.withLocked(loanId) { found ->
            val loan = requireNotNull(found) { "Loan not found: ${loanId.value}" }
            requireRepayable(loan)
            installments.findByLoan(loanId).flatMap { schedule ->
                val target = requireNotNull(schedule.firstOrNull { it.id == installmentId }) {
                    "Installment not found on loan ${loanId.value}"
                }
                if (target.paid) {
                    throw LoanRepaymentRefusedException(
                        LoanRepaymentRefusedException.INSTALLMENT_PAID,
                        "Installment already paid",
                    )
                }
                repayments.findPending(loanId).flatMap { pending ->
                    if (pending?.targetInstallmentId == installmentId) {
                        Uni.createFrom().item(pending)
                    } else {
                        repayments.refuseWhileInProgress(loanId)
                            .flatMap { repayments.countRefusedFor(installmentId) }
                            .flatMap { refused -> repayments.create(remainderOf(loan, target, refused, requestedBy)) }
                            .call { saved -> shadow.committed(loan, saved, schedule) }
                    }
                }
            }
        }.flatMap { finish(it) }
            .flatMap { installments.findByLoan(loanId) }
            .map { schedule -> schedule.first { it.id == installmentId } }

    /** Carries a claimed PENDING repayment on from where it stopped, exactly as its caller's retry would. */
    fun resume(repayment: LoanRepayment): Uni<LoanRepayment> = finish(repayment)

    // --- Step 1: the split -------------------------------------------------------------------------

    /**
     * A WRITTEN_OFF loan has no asset left to reduce: its installments still read unpaid and accrued, and
     * a repayment would credit both receivables a second time. A recovery is recovery income and needs
     * its own flow (#1245).
     */
    private fun requireRepayable(loan: Loan) {
        val refusal = when (loan.status) {
            LoanStatus.WRITTEN_OFF ->
                "Loan ${loan.id.value} is WRITTEN_OFF: a recovery is not a repayment and must be booked as " +
                    "recovery income, not against a derecognized asset"
            in NO_EXPOSURE -> "Loan has no recognized exposure"
            else -> return
        }
        throw LoanRepaymentRefusedException(LoanRepaymentRefusedException.LOAN_NOT_REPAYABLE, refusal)
    }

    private fun split(
        loan: Loan,
        schedule: List<LoanInstallment>,
        amount: Money,
        idempotencyKey: String,
        requestedBy: String,
        today: LocalDate,
    ): LoanRepayment {
        val id = Ids.newId()
        val order = loan.allocationOrder ?: RepaymentAllocation.DEFAULT_ORDER
        val allocated = try {
            RepaymentAllocation.allocate(amount, RepaymentAllocation.dueOn(today, schedule), order)
        } catch (e: RepaymentExceedsDueException) {
            throw LoanRepaymentRefusedException(
                LoanRepaymentRefusedException.EXCEEDS_DUE,
                "Repayment of ${e.offered} exceeds the ${e.payable} due on $today; " +
                    "early settlement has its own quote",
            ).apply { initCause(e) }
        }
        return LoanRepayment(
            id = id,
            loanId = loan.id,
            source = RepaymentSource.AMOUNT,
            idempotencyKey = idempotencyKey,
            amount = amount,
            allocationOrder = order,
            lines = allocated.map { it.under(ownReference(loan, id)) },
            debitReference = "${ownReference(loan, id)}:debit",
            businessDate = today,
            requestedBy = requestedBy,
            requestedAt = now(),
            synthetic = SyntheticTaintKafkaRail.currentlyTainted(),
        )
    }

    /**
     * All that is left of [target], due or not. An installment no repayment has touched keeps the
     * posting references this endpoint has always used, so what a call the previous version left half done
     * already posted is not booked again. One case is not covered: that version could book the
     * interest of a not yet accrued installment directly as income under the `:interest` reference. The
     * accrual here recognizes it a second time, and the ledger answers the reused reference with the old
     * journal. Such calls must be finished before this version runs (V43).
     *
     * Once part of it is settled the amount differs, and so must the references. The debit uses the
     * repayment's own reference, except for the first one of an untouched installment on a loan that
     * [Loan.keepsEarlierDebitReference].
     */
    private fun remainderOf(loan: Loan, target: LoanInstallment, refused: Long, requestedBy: String): LoanRepayment {
        val id = Ids.newId()
        val own = ownReference(loan, id)
        val untouched = !target.isPartlySettled()
        val parts = listOf(
            RepaymentComponent.PRINCIPAL to target.outstandingPrincipal(),
            RepaymentComponent.INTEREST to target.outstandingInterest(),
        ).filter { it.second.isPositive() }
        return LoanRepayment(
            id = id,
            loanId = loan.id,
            source = RepaymentSource.INSTALLMENT,
            idempotencyKey = "installment:${target.id}:${refused + 1}",
            targetInstallmentId = target.id,
            amount = target.outstandingPrincipal() + target.outstandingInterest(),
            allocationOrder = parts.map { it.first }.ifEmpty { listOf(RepaymentComponent.PRINCIPAL) },
            lines = parts.map { (component, amount) ->
                AllocatedComponent(target.id, target.number, component, amount)
                    // `${loan.id}` and not its value: this is the string the endpoint has always posted.
                    .under(if (untouched) "loan:${loan.id}" else own)
            },
            debitReference = if (loan.keepsEarlierDebitReference && untouched && refused == 0L) {
                LoanCashReferences.repaymentDebit(loan.id, target.number)
            } else {
                "$own:debit"
            },
            businessDate = AccountingClock.bank(clock).today(),
            requestedBy = requestedBy,
            requestedAt = now(),
            synthetic = SyntheticTaintKafkaRail.currentlyTainted(),
        )
    }

    private fun ownReference(loan: Loan, repaymentId: UUID) = "loan:${loan.id.value}:repayment:$repaymentId"

    private fun AllocatedComponent.under(prefix: String) =
        RepaymentLine(this, "$prefix:inst:$installmentNumber:${component.name.lowercase()}")

    // --- Steps 2 and 3: carry it out ---------------------------------------------------------------

    private fun finish(repayment: LoanRepayment): Uni<LoanRepayment> = when (repayment.status) {
        RepaymentStatus.COMPLETED -> Uni.createFrom().item(repayment)
        RepaymentStatus.REFUSED -> Uni.createFrom().failure(repayment.refusal())
        // Everything that can fail for good comes before the debit. After it: the ledger looks a reference up
        // before its day lock, the lines are dated for the open day at each attempt, and settling is local.
        RepaymentStatus.PENDING -> requireLoanOnBook(repayment)
            .flatMap { accrueInterestOf(repayment) { !it.dueDate.isAfter(repayment.businessDate) } }
            .flatMap { debit(repayment) }
            .flatMap { requireLoanOnBook(repayment) }
            // Interest that is not due yet is earned by being paid: a refused debit must not recognize it.
            .flatMap { accrueInterestOf(repayment) { true } }
            .flatMap { postLines(repayment) }
            .flatMap { settle(repayment) }
            .onFailure { it !is LoanRepaymentRefusedException }.transform { failure ->
                log.warnf(failure, "loan repayment %s is not complete; it stays PENDING for a retry", repayment.id)
                LoanRepaymentIncompleteException(failure)
            }
    }

    private fun LoanRepayment.refusal() = LoanRepaymentRefusedException(
        refusalCode ?: LoanRepaymentRefusedException.DEBIT_REFUSED,
        refusalReason ?: "Repayment was refused",
    )

    /** Fails unless the borrower was debited; a definitive "no" also closes the repayment as REFUSED. */
    private fun debit(repayment: LoanRepayment): Uni<Unit> {
        if (repayment.amount.isZero() || repayment.debitConfirmedAt != null) return Uni.createFrom().item(Unit)
        return debitAccountOf(repayment)
            .flatMap { account -> repayments.startDebit(repayment.id, account) }
            .flatMap { bound -> if (bound == null) requireDebited(repayment.id) else sendDebit(repayment, bound) }
    }

    private fun sendDebit(repayment: LoanRepayment, account: UUID): Uni<Unit> = borrowerCredit.debitOn(
        repayment.debitReference,
        account,
        repayment.amount,
        BorrowerCreditPort.REPAYMENT,
        repayment.businessDate,
    ).flatMap { outcome ->
        when (outcome) {
            BorrowerDebitOutcome.CONFIRMED -> repayments.confirmDebit(repayment.id, now()).replaceWith(Unit)
            BorrowerDebitOutcome.REFUSED -> refuseDebit(repayment, Int.MAX_VALUE)
            // Final only if no other request was ever sent: an earlier one may still have landed.
            BorrowerDebitOutcome.REJECTED -> refuseDebit(repayment, maxDebitAttempts = 1)
        }
    }

    private fun refuseDebit(repayment: LoanRepayment, maxDebitAttempts: Int): Uni<Unit> = refuse(
        repayment,
        LoanRepaymentRefusedException.DEBIT_REFUSED,
        "The borrower's account was not debited; repayment not recorded",
        maxDebitAttempts,
    )

    /** Another caller with the same key got ahead: go on only if it confirmed the debit. */
    private fun requireDebited(id: UUID): Uni<Unit> = repayments.findById(id).map { current ->
        checkNotNull(current) { "Repayment $id disappeared" }
        if (current.status == RepaymentStatus.REFUSED) throw current.refusal()
        check(current.debitConfirmedAt != null) { "The debit of repayment $id is not confirmed" }
    }

    private fun debitAccountOf(repayment: LoanRepayment): Uni<UUID> {
        repayment.debitAccountId?.let { return Uni.createFrom().item(it) }
        val currency = repayment.amount.currency.code
        return loans.findById(repayment.loanId).flatMap { loan ->
            checkNotNull(loan) { "Loan ${repayment.loanId.value} disappeared" }
            borrowerAccounts.findCurrentAccount(loan.partyId, currency)
        }.flatMap { account ->
            if (account == null) {
                refuse(
                    repayment,
                    LoanRepaymentRefusedException.NO_DEBIT_ACCOUNT,
                    "Loan ${repayment.loanId.value}: the borrower has no active CURRENT account in $currency " +
                        "to debit; repayment not recorded",
                    maxDebitAttempts = 0,
                )
            } else {
                Uni.createFrom().item(account)
            }
        }
    }

    /** Records the refusal, then fails with it; stays PENDING if the refusal does not hold any more. */
    private fun <T> refuse(repayment: LoanRepayment, code: String, reason: String, maxDebitAttempts: Int): Uni<T> =
        loans.withLocked(repayment.loanId) {
            repayments.refuse(repayment.id, code, reason, now(), maxDebitAttempts)
        }.map { changed ->
            check(changed == 1) { "Repayment ${repayment.id} may have been debited by another request" }
            throw LoanRepaymentRefusedException(code, reason)
        }

    /**
     * Money may have been taken for this repayment, so it is neither dropped nor posted against an asset that
     * is no longer there: it stays PENDING, is counted by the backlog gauge and needs a person.
     * The loan lock and [refuseWhileInProgress] keep every known path from getting here.
     */
    private fun requireOnBook(loan: Loan?, repayment: LoanRepayment): Loan {
        checkNotNull(loan) { "Loan ${repayment.loanId.value} disappeared" }
        if (loan.status == LoanStatus.WRITTEN_OFF || loan.status in NO_EXPOSURE) {
            log.errorf(
                "loan repayment %s (debit confirmed at %s) is open but its loan is %s; it needs manual resolution",
                repayment.id,
                repayment.debitConfirmedAt,
                loan.status,
            )
            error("Loan ${loan.id.value} is ${loan.status} and cannot take repayment ${repayment.id}")
        }
        return loan
    }

    private fun requireLoanOnBook(repayment: LoanRepayment): Uni<Unit> =
        loans.findById(repayment.loanId).map { requireOnBook(it, repayment) }.replaceWith(Unit)

    /**
     * Interest is only ever settled against a receivable. An installment whose interest is not accrued yet
     * is accrued in full first, so neither a partial payment nor a later pass can recognize it again.
     */
    private fun accrueInterestOf(repayment: LoanRepayment, which: (LoanInstallment) -> Boolean): Uni<Unit> {
        val interestOn = repayment.lines.filter { it.allocated.component == RepaymentComponent.INTEREST }
            .map { it.allocated.installmentId }.toSet()
        if (interestOn.isEmpty()) return Uni.createFrom().item(Unit)
        return installments.findByLoan(repayment.loanId).flatMap { schedule ->
            inSequence(schedule.filter { it.id in interestOn && !it.interestAccrued && which(it) }) {
                accrualProgress.accrueInterest(it, repayment.businessDate, ledger, clock)
            }
        }
    }

    private fun postLines(repayment: LoanRepayment): Uni<Unit> = inSequence(repayment.lines) { line ->
        ledger.post(
            LedgerPosting(
                line.postingReference,
                repayment.loanId.value,
                line.allocated.amount,
                postingKindOf(line.allocated.component),
                // Booked into the open day even when a retry comes later; the value date stays the request's.
                accountingDate = AccountingClock.bank(clock).today(),
                valueDate = repayment.businessDate,
            ),
        )
    }

    private fun postingKindOf(component: RepaymentComponent): PostingKind = when (component) {
        RepaymentComponent.PRINCIPAL -> PostingKind.PRINCIPAL_REPAYMENT
        RepaymentComponent.INTEREST -> PostingKind.INTEREST_SETTLEMENT
        RepaymentComponent.FEES, RepaymentComponent.PENALTY ->
            error("Lending charges no $component, so none can have been allocated")
    }

    private fun settle(repayment: LoanRepayment): Uni<LoanRepayment> = loans.withLocked(repayment.loanId) { found ->
        repayments.findById(repayment.id).flatMap { current ->
            checkNotNull(current) { "Repayment ${repayment.id} disappeared" }
            if (current.status != RepaymentStatus.PENDING) {
                // A concurrent call with the same key finished first.
                Uni.createFrom().item(current)
            } else {
                val loan = requireOnBook(found, repayment)
                installments.findByLoan(loan.id).flatMap { schedule -> settleSchedule(loan, current, schedule) }
            }
        }
    }

    private fun settleSchedule(
        loan: Loan,
        repayment: LoanRepayment,
        schedule: List<LoanInstallment>,
    ): Uni<LoanRepayment> {
        val at = now()
        val zero = Money.zero(loan.principal.currency.code)
        val byInstallment = repayment.lines.map { it.allocated }.groupBy { it.installmentId }
        fun part(row: LoanInstallment, component: RepaymentComponent) = byInstallment[row.id].orEmpty()
            .filter { it.component == component }.fold(zero) { total, line -> total + line.amount }
        // The named installment as well: one that owes nothing has no line and is still paid by this.
        val touched = byInstallment.keys + setOfNotNull(repayment.targetInstallmentId)
        check(schedule.map { it.id }.containsAll(touched)) { "A repaid installment is no longer on the loan" }
        val settled = schedule.filter { it.id in touched }.map { row ->
            row.settle(part(row, RepaymentComponent.PRINCIPAL), part(row, RepaymentComponent.INTEREST), at)
        }
        val after = schedule.map { row -> settled.firstOrNull { it.id == row.id } ?: row }
        return inSequence(settled) { row ->
            installments.recordSettlement(row).invoke { changed ->
                check(changed == 1) { "Repayment did not settle installment ${row.number}" }
            }
        }
            .flatMap { repayments.complete(repayment.id, at) }
            .invoke { changed -> check(changed == 1) { "Repayment ${repayment.id} was not completed" } }
            .flatMap { if (after.all { it.paid }) close(loan) else Uni.createFrom().item(loan) }
            .flatMap { current -> emitRepaid(current, settled.filter { it.paid }, after, at) }
            .map { repayment.copy(status = RepaymentStatus.COMPLETED, finishedAt = at) }
    }

    private fun close(loan: Loan): Uni<Loan> = provisioning.releaseAllowance(loan, events, clock)
        .flatMap { loans.update(loan.copy(status = LoanStatus.CLOSED)) }

    /** One fact per installment, when it becomes paid: its v1 reference is the installment's, used once. */
    private fun emitRepaid(
        loan: Loan,
        paid: List<LoanInstallment>,
        schedule: List<LoanInstallment>,
        at: OffsetDateTime,
    ): Uni<Unit> {
        val unpaid = schedule.filter { !it.paid }
            .fold(Money.zero(loan.principal.currency.code)) { total, row -> total + row.outstandingPrincipal() }
        return inSequence(paid) { row ->
            events.emitExposureFact(loan, LoanExposureChange.Repaid(row, unpaid), at.toInstant())
        }
    }

    private fun <T : Any> inSequence(items: List<T>, step: (T) -> Uni<*>): Uni<Unit> = Multi.createFrom()
        .iterable(items)
        .onItem().transformToUniAndConcatenate { item -> step(item).replaceWith(Unit) }
        .collect().asList().replaceWith(Unit)

    /** At the precision the database keeps, so a replayed receipt equals the first answer. */
    private fun now(): OffsetDateTime =
        OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val MAX_KEY_LENGTH = 255
        val NO_EXPOSURE = setOf(LoanStatus.CLOSED, LoanStatus.UNWOUND, LoanStatus.SETTLED, LoanStatus.WITHDRAWN)
    }
}
