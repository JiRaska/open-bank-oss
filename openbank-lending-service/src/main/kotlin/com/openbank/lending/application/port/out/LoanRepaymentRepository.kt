// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.port.out

import com.openbank.lending.domain.model.LoanExit
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.product.ir.RepaymentComponent
import io.smallrye.mutiny.Uni
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Repayment intents and receipts (ADR-0264 phase D), and what else holds a loan: a backfill void and an
 * open settlement or withdrawal. [create], [complete] and [refuse] join the
 * caller's transaction and are only correct under [LoanRepository.withLocked]: the loan lock is what
 * keeps two repayments from being split over the same due amount.
 */
@Suppress("TooManyFunctions")
interface LoanRepaymentRepository {
    /** Writes the intent. It must commit before the first external call that carries its references. */
    fun create(repayment: LoanRepayment): Uni<LoanRepayment>

    fun findById(id: UUID): Uni<LoanRepayment?>

    fun findByKey(loanId: LoanId, source: RepaymentSource, idempotencyKey: String): Uni<LoanRepayment?>

    /** The one repayment of [loanId] whose outcome is not known yet, if any. */
    fun findPending(loanId: LoanId): Uni<LoanRepayment?>

    /** How many [RepaymentSource.INSTALLMENT] repayments of this installment were refused. */
    fun countRefusedFor(installmentId: UUID): Uni<Long>

    /**
     * Counts one debit request that is about to be sent, and binds the account on the first. Returns the
     * bound account, which may be an earlier caller's, or null when no debit may be sent any more: the
     * repayment is finished or its debit is already confirmed.
     */
    fun startDebit(id: UUID, accountId: UUID): Uni<UUID?>

    /** Records that the borrower was debited. Changes nothing when that is already recorded. */
    fun confirmDebit(id: UUID, at: OffsetDateTime): Uni<Int>

    /** Rows changed: 1, or 0 when the repayment is no longer PENDING. */
    fun complete(id: UUID, at: OffsetDateTime): Uni<Int>

    /**
     * As [complete]. Also 0 when the debit is confirmed, or when more than [maxDebitAttempts] debit
     * requests were started: then the refusal in hand does not speak for all of them.
     */
    fun refuse(id: UUID, code: String, reason: String, at: OffsetDateTime, maxDebitAttempts: Int): Uni<Int>

    /** Claims up to [limit] PENDING repayments due for recovery and puts their next one off to [next]. */
    fun claimForRecovery(now: OffsetDateTime, next: OffsetDateTime, limit: Int): Uni<List<LoanRepayment>>

    /** How many repayments are PENDING, and since when the oldest one is. */
    fun pendingBacklog(): Uni<PendingRepayments>

    /** Marks [loanId] as being voided. Joins the caller's transaction, which holds the loan lock. */
    fun startVoid(loanId: LoanId, voidRequestId: UUID, at: OffsetDateTime): Uni<Unit>

    /** Which of [loanIds] carry the mark. */
    fun voidsStarted(loanIds: Collection<UUID>): Uni<Set<UUID>>

    fun isVoidStarted(loanId: LoanId): Uni<Boolean> = voidsStarted(listOf(loanId.value)).map { it.isNotEmpty() }

    /** The settlement or withdrawal of [loanId] that is committed but not finished, if any. */
    fun findOpenExit(loanId: LoanId): Uni<LoanExit?>

    /**
     * Writes the intent. Joins the caller's transaction, which holds the loan lock and must commit before
     * the first posting that carries its references.
     */
    fun startExit(exit: LoanExit): Uni<LoanExit>

    /** Rows changed: 1, or 0 when it was already complete. While it is open the loan row cannot change. */
    fun completeExit(loanId: LoanId, at: OffsetDateTime): Uni<Int>

    /** Whether the borrower is known to have received the disbursed cash of [loanId]. */
    fun isDisbursementConfirmed(loanId: LoanId): Uni<Boolean>

    /** The debit already bound to the open exit of [loanId], or null. */
    fun findCashDebit(loanId: LoanId): Uni<CashDebit?>

    /**
     * The account and attempt of the next cash debit of the open exit of [loanId]; binds [accountId] when
     * none is bound yet. Null when the exit is no longer open. Commits before it returns.
     */
    fun startCashDebit(loanId: LoanId, accountId: UUID): Uni<CashDebit?>

    /**
     * Spends [attempt] after a refused debit and puts the next recovery off to [nextRecoveryAt]. Rows
     * changed: 0 when another caller already did.
     */
    fun refuseCashDebit(loanId: LoanId, nonce: UUID, nextRecoveryAt: OffsetDateTime): Uni<Int>

    /** As [claimForRecovery], for open settlements and withdrawals. */
    fun claimExitsForRecovery(now: OffsetDateTime, next: OffsetDateTime, limit: Int): Uni<List<LoanExit>>

    /** As [pendingBacklog], for open settlements and withdrawals. */
    fun openExitBacklog(): Uni<PendingRepayments>

    /** Per installment of [loanIds], what repayments completed on or before [asOf] (UTC date) settled. */
    fun settledOn(loanIds: Collection<UUID>, asOf: LocalDate): Uni<Map<UUID, SettledAmounts>>

    /** Per component, what the repayments of [loanId] completed after [since] settled. */
    fun settledAfter(loanId: LoanId, since: OffsetDateTime): Uni<Map<RepaymentComponent, BigDecimal>>

    /** Which of [loanIds] have a repayment that was not refused. */
    fun loansWithRepayments(loanIds: Collection<UUID>): Uni<Set<UUID>>

    companion object {
        /** The pause after a refused withdrawal debit: each attempt stores a failed transaction. */
        val REFUSED_DEBIT_DELAY: Duration = Duration.ofDays(1)

        /** How long a PENDING repayment is left to its caller, and the pause between two recoveries. */
        val RECOVERY_DELAY: Duration = Duration.ofMinutes(5)
    }
}

/** One debit request of a withdrawal: the random [nonce] is part of its reference. */
data class CashDebit(val accountId: UUID, val nonce: UUID)

data class PendingRepayments(val count: Long, val oldestRequestedAt: OffsetDateTime?)
