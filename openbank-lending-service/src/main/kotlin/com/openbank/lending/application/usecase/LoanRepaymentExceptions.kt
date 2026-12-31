// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.LoanRepaymentRepository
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
 * Fails while [loanId] has a repayment without a known outcome or is being voided. Every operation that
 * settles or derecognizes the loan calls this under the loan lock: the other one may already have posted
 * part of its legs, and booking the same principal again would take it off the ledger twice.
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
    .flatMap { refuseWhileVoiding(loanId) }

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
