// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.AccrualProgressPort
import com.openbank.lending.application.port.out.InstallmentRepository
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.LoanRepository
import com.openbank.lending.application.port.out.ProvisioningRepository
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanProvisioningRecord
import com.openbank.lending.domain.model.LoanStatus
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.time.LocalDate

/**
 * Read side of the ledger backfill (#10746): the in-scope loans with their full schedule and
 * provisioning history. Read-only — it never writes lending's tables.
 */
@ApplicationScoped
class LedgerBackfillBookReader(
    private val loans: LoanRepository,
    private val installments: InstallmentRepository,
    private val provisioning: ProvisioningRepository,
    private val repayments: LoanRepaymentRepository,
    private val accruals: AccrualProgressPort,
) {
    /** The dry run over the loans of [scope], booked into [cutoverDate]. */
    fun plan(scope: BackfillScope, cutoverDate: LocalDate): Uni<BackfillPlan> =
        load(scope).flatMap { rows -> planOver(rows, cutoverDate) }

    fun planOver(
        rows: List<Triple<Loan, List<LoanInstallment>, List<LoanProvisioningRecord>>>,
        cutoverDate: LocalDate,
    ): Uni<BackfillPlan> = repayments.loansWithRepayments(rows.map { it.first.id.value }).map { repaid ->
        LedgerBackfillPlanner.plan(cutoverDate, rows, LedgerBackfillService.BUSINESS_ZONE, repaid)
    }

    /**
     * What a void has to offset: the loans of [scope] that are still ACTIVE. One loan that can no longer be
     * reconstructed refuses the whole plan. That must not strand a loan whose void has already begun, so
     * in that case the plan is only those: they are frozen and always reconstruct to the same legs.
     */
    fun planVoid(scope: BackfillScope, voidDate: LocalDate): Uni<BackfillPlan> = load(scope).flatMap { all ->
        val active = all.filter { it.first.status == LoanStatus.ACTIVE }
        planOver(active, voidDate).flatMap { plan ->
            if (plan.executable) {
                Uni.createFrom().item(plan)
            } else {
                repayments.voidsStarted(active.map { it.first.id.value }).flatMap { begun ->
                    if (begun.isEmpty()) {
                        Uni.createFrom().item(plan)
                    } else {
                        planOver(active.filter { it.first.id.value in begun }, voidDate)
                    }
                }
            }
        }
    }

    /**
     * The legs of one [loan] as its book stands now, for a caller that holds the loan lock. An accrual that
     * has begun without a receipt may already be in the ledger, so it makes the loan unsupported.
     */
    fun planLocked(loan: Loan): Uni<LoanBackfillPlan> = installments.findByLoan(loan.id).flatMap { rows ->
        provisioningHistory(loan).flatMap { history ->
            planOver(listOf(Triple(loan, rows, history)), LocalDate.EPOCH).map { it.loans.single() }
        }
    }.flatMap { plan ->
        accruals.hasUnfinished(loan.id).map { unfinished ->
            if (unfinished) plan.copy(unsupportedReason = "an interest accrual has no receipt yet") else plan
        }
    }

    fun load(scope: BackfillScope) = loans.findRecent(LedgerBackfillService.MAX_LOANS + 1).flatMap { all ->
        check(all.size <= LedgerBackfillService.MAX_LOANS) {
            "more than $LedgerBackfillService.MAX_LOANS loans: the backfill refuses rather than truncating"
        }
        val inScope = all.filter {
            it.disbursedAt.atZoneSameInstant(
                LedgerBackfillService.BUSINESS_ZONE,
            ).toLocalDate().isBefore(scope.disbursedBefore)
        }
        if (inScope.isEmpty()) {
            Uni.createFrom().item(emptyList())
        } else {
            installments.findByLoans(inScope.map { it.id.value }).flatMap { rows ->
                val byLoan = rows.groupBy { it.loanId }
                Multi.createFrom().iterable(inScope)
                    .onItem().transformToUniAndConcatenate { loan ->
                        provisioningHistory(loan).map { history ->
                            Triple(loan, byLoan[loan.id].orEmpty(), history)
                        }
                    }
                    .collect().asList()
            }
        }
    }

    /** Every provisioning record of [loan], walked back from the latest the way the live delta is computed. */
    private fun provisioningHistory(loan: Loan): Uni<List<LoanProvisioningRecord>> =
        provisioning.findLatestByLoan(loan.id).flatMap { latest -> walkBack(loan, latest, emptyList()) }

    private fun walkBack(
        loan: Loan,
        current: LoanProvisioningRecord?,
        acc: List<LoanProvisioningRecord>,
    ): Uni<List<LoanProvisioningRecord>> = if (current == null) {
        Uni.createFrom().item(acc)
    } else {
        provisioning.findLatestBefore(loan.id, current.period).flatMap { walkBack(loan, it, listOf(current) + acc) }
    }
}
