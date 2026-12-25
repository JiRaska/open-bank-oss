// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.domain.model.LoanExitKind
import com.openbank.libs.domain.identifiers.LoanId
import io.smallrye.mutiny.Uni

/**
 * A repayment refused for a reason the caller can act on, with a stable machine [code]. Nothing was
 * debited and nothing was posted. A subtype of [IllegalStateException] so a caller that does not know
 * it still sees a refusal.
 */
class LoanRepaymentRefusedException(val code: String, message: String) : IllegalStateException(message) {
    companion object {
        const val LOAN_NOT_REPAYABLE: String = "LOAN_NOT_REPAYABLE"

        /** More money than the loan's allocation order can settle today; early settlement is another flow. */
        const val EXCEEDS_DUE: String = "REPAYMENT_EXCEEDS_DUE"

        /** Another repayment of the loan has no known outcome yet; it must be retried to its end first. */
        const val IN_PROGRESS: String = "REPAYMENT_IN_PROGRESS"

        /** A settlement of the loan is committed but not finished; its amounts must stay what is owed. */
        const val SETTLEMENT_IN_PROGRESS: String = "SETTLEMENT_IN_PROGRESS"

        /** As [SETTLEMENT_IN_PROGRESS], for a statutory withdrawal. */
        const val WITHDRAWAL_IN_PROGRESS: String = "WITHDRAWAL_IN_PROGRESS"

        /** An interest accrual of the loan has begun and is not confirmed, so what is recognized is not known. */
        const val ACCRUAL_IN_PROGRESS: String = "ACCRUAL_IN_PROGRESS"

        const val NO_DEBIT_ACCOUNT: String = "NO_DEBIT_ACCOUNT"

        /** The borrower's account was not debited, e.g. for insufficient funds. */
        const val DEBIT_REFUSED: String = "DEBIT_REFUSED"

        const val INSTALLMENT_PAID: String = "INSTALLMENT_PAID"
    }
}

/**
 * The repayment is committed but a later step failed or gave no answer, so money may have moved. The
 * same request with the same key carries on from there.
 */
class LoanRepaymentIncompleteException(cause: Throwable) : RuntimeException(MESSAGE, cause) {
    companion object {
        const val CODE: String = "REPAYMENT_INCOMPLETE"

        /** Fixed: the cause may name another service's internals, so it is for the log only. */
        const val MESSAGE: String =
            "The repayment was accepted but is not complete; repeat the same request to finish it"
    }
}

/**
 * The settlement or withdrawal is committed but a later step failed or gave no answer, so it may be partly
 * posted. The same request carries on from there, with the same amounts.
 */
class LoanExitIncompleteException(kind: LoanExitKind, cause: Throwable) :
    RuntimeException("The ${kind.name.lowercase()} was accepted but is not complete; $RETRY", cause) {
    val code: String = "${kind.name}_INCOMPLETE"

    private companion object {
        const val RETRY = "repeat the same request to finish it"
    }
}

/**
 * Fails while [loanId] has a repayment without a known outcome or is frozen ([refuseWhileFrozen]). Every
 * operation that settles or derecognizes the loan calls this under the loan lock: the other one may already
 * have posted part of its legs, and booking the same principal again would take it off the ledger twice.
 */
internal fun LoanRepaymentRepository.refuseWhileInProgress(loanId: LoanId): Uni<Unit> = findPending(loanId)
    .invoke { pending ->
        if (pending != null) {
            throw LoanRepaymentRefusedException(
                LoanRepaymentRefusedException.IN_PROGRESS,
                "Repayment ${pending.id} of this loan is not complete; it must finish before the loan can change",
            )
        }
    }
    .flatMap { refuseWhileFrozen(loanId) }

/** What every change of a loan's status or debt checks under the loan lock. */
internal fun LoanRepaymentRepository.refuseWhileFrozen(loanId: LoanId): Uni<Unit> =
    refuseWhileVoiding(loanId).flatMap { refuseWhileExiting(loanId) }

/**
 * Fails while a settlement or withdrawal of [loanId] is open. Its amounts are committed and may be posted
 * already, so nothing may change what is owed until it is finished.
 */
internal fun LoanRepaymentRepository.refuseWhileExiting(loanId: LoanId): Uni<Unit> = findOpenExit(loanId)
    .map { exit ->
        when (exit?.kind) {
            null -> Unit
            LoanExitKind.SETTLEMENT -> throw LoanRepaymentRefusedException(
                LoanRepaymentRefusedException.SETTLEMENT_IN_PROGRESS,
                "A settlement of loan ${loanId.value} is not complete; repeat the settle request to finish it",
            )
            LoanExitKind.WITHDRAWAL -> throw LoanRepaymentRefusedException(
                LoanRepaymentRefusedException.WITHDRAWAL_IN_PROGRESS,
                "A withdrawal of loan ${loanId.value} is not complete; repeat the withdrawal request to finish it",
            )
        }
    }

/**
 * The one guard of a backfill void: every path that posts for a loan or changes its status calls it under
 * the loan lock. The void offsets exactly the legs it compared under that lock, so nothing may add one.
 */
internal fun LoanRepaymentRepository.refuseWhileVoiding(loanId: LoanId): Uni<Unit> = isVoidStarted(loanId)
    .map { voiding ->
        if (voiding) {
            throw LoanRepaymentRefusedException(
                LoanRepaymentRefusedException.LOAN_NOT_REPAYABLE,
                "Loan ${loanId.value} is being voided",
            )
        }
    }
