// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.BorrowerAccountLookupPort
import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.BorrowerDebitOutcome
import com.openbank.lending.application.port.out.CashDebit
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanExit
import com.openbank.libs.domain.money.Money
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Takes back the cash of a statutory withdrawal: the outstanding principal and the day interest of the
 * committed [LoanExit]. It succeeds only when the borrower was debited, so nothing is unwound for money
 * that never came back. Runs outside any transaction; a retry sends the same reference and value date.
 */
@ApplicationScoped
class WithdrawalCashCollector(
    private val repayments: LoanRepaymentRepository,
    private val accounts: BorrowerAccountLookupPort,
    private val credit: BorrowerCreditPort,
    private val clock: Clock,
) {
    fun collect(loan: Loan, exit: LoanExit): Uni<Unit> {
        val owed = exit.principal.amount + exit.charge.amount
        if (owed.isZero()) return Uni.createFrom().item(Unit)
        // A bound debit is sent again as it is: it may already have been taken, and then the account
        // need not be found, or even be open, for the repeat to be answered.
        return repayments.findCashDebit(loan.id).flatMap { bound ->
            if (bound != null) Uni.createFrom().item(bound) else bind(loan, owed)
        }.flatMap { debit ->
            // Null: a concurrent caller finished the exit, which it can only after a confirmed debit.
            if (debit == null) Uni.createFrom().item(Unit) else send(loan, exit, debit)
        }
    }

    private fun bind(loan: Loan, owed: Money): Uni<CashDebit?> =
        repayments.isDisbursementConfirmed(loan.id).flatMap { confirmed ->
            check(confirmed) {
                "Disbursement of loan ${loan.id.value} to the borrower is not confirmed; nothing is debited"
            }
            accounts.findCurrentAccount(loan.partyId, owed.currency.code)
        }.flatMap { account ->
            checkNotNull(account) { "Borrower has no current account in ${owed.currency.code}" }
            repayments.startCashDebit(loan.id, account)
        }

    private fun send(loan: Loan, exit: LoanExit, debit: CashDebit): Uni<Unit> = credit.debitOn(
        reference(loan, debit.nonce),
        debit.accountId,
        exit.principal.amount + exit.charge.amount,
        BorrowerCreditPort.DISBURSEMENT_UNWIND,
        exit.businessDate,
    ).flatMap { outcome ->
        when (outcome) {
            BorrowerDebitOutcome.CONFIRMED -> Uni.createFrom().item(Unit)
            BorrowerDebitOutcome.REFUSED -> repayments.refuseCashDebit(
                loan.id,
                debit.nonce,
                OffsetDateTime.now(clock).plus(LoanRepaymentRepository.REFUSED_DEBIT_DELAY),
            ).map { error("The borrower's account was not debited") }
            // Nothing was stored for this request, so the same reference is sent again.
            BorrowerDebitOutcome.REJECTED -> Uni.createFrom().failure(IllegalStateException("The debit was rejected"))
        }
    }

    // Not derivable from the loan: a key someone else already used would be answered as this debit.
    private fun reference(loan: Loan, nonce: UUID) = "withdraw-cash-${loan.id.value}-$nonce"
}
