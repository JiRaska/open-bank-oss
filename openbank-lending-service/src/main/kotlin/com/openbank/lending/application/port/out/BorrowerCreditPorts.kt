// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.application.port.out

import com.openbank.libs.domain.money.Money
import io.smallrye.mutiny.Uni
import java.time.LocalDate
import java.util.UUID

/**
 * Resolves the borrower's own CURRENT account for a disbursement — a party may hold several
 * accounts (checking, savings), and a loan is disbursed to the one the customer actually spends
 * from, in the loan's own currency.
 */
interface BorrowerAccountLookupPort {
    /** The party's CURRENT account in [currency], or null if the party has none. */
    fun findCurrentAccount(partyId: UUID, currency: String): Uni<UUID?>
}

/**
 * Credits the borrower's account with disbursed loan cash, or debits it to unwind a disbursement
 * (CCD2 cooling-off withdrawal). The loan book's own ledger journal
 * ([com.openbank.lending.infrastructure.client.LendingJournalFactory]) only ever touches internal
 * GL accounts — Loans Receivable and Funding Clearing — neither of which is the customer's own
 * account. Crediting the customer is a second, separate booking against transaction-service, the
 * same shape `account-service` uses for the welcome bonus.
 */
interface BorrowerCreditPort {
    /** Succeeds once the credit is confirmed. Retrying [reference] refers to the same transaction. */
    fun credit(reference: String, borrowerAccountId: UUID, amount: Money): Uni<Unit>

    /** Retries use the same date and account even across a business day rollover. */
    fun creditOn(reference: String, borrowerAccountId: UUID, amount: Money, valueDate: LocalDate): Uni<Unit> =
        Uni.createFrom().failure(UnsupportedOperationException("Borrower credit backend cannot confirm dated credits"))

    /**
     * Idempotent per [reference]. [description] is what the borrower sees on the booked transaction:
     * a disbursement unwind and a scheduled repayment are both debits, but not the same event.
     */
    fun debit(
        reference: String,
        borrowerAccountId: UUID,
        amount: Money,
        description: String = DISBURSEMENT_UNWIND,
    ): Uni<Unit>

    /**
     * As [debit], but it answers what happened to the money, on a caller-fixed date. Anything that is
     * none of them (a timeout, a lost connection, a server error) is a failure of the [Uni]: the account
     * may or may not be debited, so retry the same [reference]. One call sends one request.
     */
    fun debitOn(
        reference: String,
        borrowerAccountId: UUID,
        amount: Money,
        description: String,
        valueDate: LocalDate,
    ): Uni<BorrowerDebitOutcome> =
        Uni.createFrom().failure(UnsupportedOperationException("Borrower credit backend cannot confirm debits"))

    companion object {
        const val DISBURSEMENT_UNWIND = "Loan disbursement unwind"
        const val REPAYMENT = "Loan repayment"
    }
}

/** The two final answers to a debit. */
enum class BorrowerDebitOutcome {
    /** The account was debited, by this call or an earlier one with the same reference. */
    CONFIRMED,

    /** The account was not debited and this reference never will be. */
    REFUSED,

    /**
     * THIS request was turned away and stored nothing. It says nothing about any other request sent with
     * the same reference, so it is final only when there was none.
     */
    REJECTED,
}
