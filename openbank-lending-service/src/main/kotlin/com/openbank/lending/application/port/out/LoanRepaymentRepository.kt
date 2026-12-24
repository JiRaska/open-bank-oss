// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.port.out

import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.libs.domain.identifiers.LoanId
import io.smallrye.mutiny.Uni
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Repayment intents and receipts (ADR-0264 phase D). [create], [complete] and [refuse] join the
 * caller's transaction and are only correct under [LoanRepository.withLocked]: the loan lock is what
 * keeps two repayments from being split over the same due amount.
 */
interface LoanRepaymentRepository {
    /** Writes the intent. It must commit before the first external call that carries its references. */
    fun create(repayment: LoanRepayment): Uni<LoanRepayment>

    fun findById(id: UUID): Uni<LoanRepayment?>

    fun findByKey(loanId: LoanId, source: RepaymentSource, idempotencyKey: String): Uni<LoanRepayment?>

    /** The one repayment of [loanId] whose outcome is not known yet, if any. */
    fun findPending(loanId: LoanId): Uni<LoanRepayment?>

    /** How many [RepaymentSource.INSTALLMENT] repayments of this installment were refused. */
    fun countRefusedFor(installmentId: UUID): Uni<Long>

    /** Binds the account to debit, once. Returns the bound account, which may be an earlier caller's. */
    fun bindDebitAccount(id: UUID, accountId: UUID): Uni<UUID>

    /** Rows changed: 1, or 0 when the repayment is no longer PENDING. */
    fun complete(id: UUID, at: OffsetDateTime): Uni<Int>

    /** As [complete]. With [beforeDebit] the repayment must also have no account bound yet. */
    fun refuse(id: UUID, code: String, reason: String, at: OffsetDateTime, beforeDebit: Boolean): Uni<Int>

    /** Per installment of [loanIds], what repayments completed on or before [asOf] (UTC date) settled. */
    fun settledOn(loanIds: Collection<UUID>, asOf: LocalDate): Uni<Map<UUID, SettledAmounts>>

    /** Total of the repayments of [loanId] completed after [since]. */
    fun totalCompletedAfter(loanId: LoanId, since: OffsetDateTime): Uni<BigDecimal>

    /** Which of [loanIds] have a repayment that was not refused. */
    fun loansWithRepayments(loanIds: Collection<UUID>): Uni<Set<UUID>>
}
