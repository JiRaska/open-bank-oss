// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.libs.domain.identifiers.LoanId

/**
 * Idempotency references of a loan's customer cash legs — the bookings on the borrower's own account
 * through transaction-service, as opposed to the loan book's GL journals.
 */
object LoanCashReferences {
    fun disbursementCredit(loanId: LoanId): String = "loan:${loanId.value}:disbursement-credit"

    /**
     * The earlier per-installment debit reference. Only for a loan that
     * [com.openbank.lending.domain.model.Loan.keepsEarlierDebitReference]; a repayment otherwise debits
     * under its own reference.
     */
    fun repaymentDebit(loanId: LoanId, installmentNumber: Int): String =
        "loan:${loanId.value}:inst:$installmentNumber:repayment-debit"
}
