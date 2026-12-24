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
    }
}

/**
 * The repayment is committed but a later step failed or gave no answer, so money may have moved. The
 * same request with the same key carries on from there.
 */
class LoanRepaymentIncompleteException(cause: Throwable) :
    RuntimeException("Repayment is not complete; retry the same request: ${cause.message}", cause)

/**
 * Fails while [loanId] has a repayment without a known outcome. Every other operation that settles or
 * derecognizes the loan calls this under the loan lock: the pending repayment may already have posted its
 * split, and booking the same principal again would take it off the ledger twice.
 */
internal fun LoanRepaymentRepository.refuseWhilePending(loanId: LoanId): Uni<Unit> = findPending(loanId).map {
    if (it != null) {
        throw LoanRepaymentRefusedException(
            LoanRepaymentRefusedException.IN_PROGRESS,
            "Repayment ${it.id} of this loan is not complete; retry it before changing the loan",
        )
    }
}
