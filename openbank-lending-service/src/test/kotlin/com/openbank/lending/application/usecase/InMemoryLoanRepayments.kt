// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentComponent
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import io.smallrye.mutiny.Uni
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The receipts table for unit tests, with its two uniqueness rules. */
class InMemoryLoanRepayments : LoanRepaymentRepository {
    val rows = linkedMapOf<UUID, LoanRepayment>()

    private fun <T> item(value: T): Uni<T> = Uni.createFrom().item(value)

    override fun create(repayment: LoanRepayment): Uni<LoanRepayment> {
        check(rows.values.none { it.loanId == repayment.loanId && it.status == RepaymentStatus.PENDING })
        check(rows.values.none { it.debitReference == repayment.debitReference })
        rows[repayment.id] = repayment
        return item(repayment)
    }

    override fun findById(id: UUID): Uni<LoanRepayment?> = item(rows[id])

    override fun findByKey(loanId: LoanId, source: RepaymentSource, idempotencyKey: String): Uni<LoanRepayment?> = item(
        rows.values.firstOrNull {
            it.loanId == loanId && it.source == source && it.idempotencyKey == idempotencyKey
        },
    )

    override fun findPending(loanId: LoanId): Uni<LoanRepayment?> =
        item(rows.values.firstOrNull { it.loanId == loanId && it.status == RepaymentStatus.PENDING })

    override fun countRefusedFor(installmentId: UUID): Uni<Long> = item(
        rows.values.count { it.targetInstallmentId == installmentId && it.status == RepaymentStatus.REFUSED }.toLong(),
    )

    override fun bindDebitAccount(id: UUID, accountId: UUID): Uni<UUID> {
        val row = rows.getValue(id)
        val bound = row.debitAccountId ?: accountId
        rows[id] = row.copy(debitAccountId = bound)
        return item(bound)
    }

    override fun complete(id: UUID, at: OffsetDateTime): Uni<Int> =
        finish(id) { it.copy(status = RepaymentStatus.COMPLETED, finishedAt = at) }

    override fun refuse(id: UUID, code: String, reason: String, at: OffsetDateTime, beforeDebit: Boolean): Uni<Int> =
        if (beforeDebit && rows.getValue(id).debitAccountId != null) {
            item(0)
        } else {
            finish(id) {
                it.copy(
                    status = RepaymentStatus.REFUSED,
                    finishedAt = at,
                    refusalCode = code,
                    refusalReason = reason,
                )
            }
        }

    private fun finish(id: UUID, change: (LoanRepayment) -> LoanRepayment): Uni<Int> {
        val row = rows.getValue(id)
        if (row.status != RepaymentStatus.PENDING) return item(0)
        rows[id] = change(row)
        return item(1)
    }

    private fun completed() = rows.values.filter { it.status == RepaymentStatus.COMPLETED }

    override fun settledOn(loanIds: Collection<UUID>, asOf: LocalDate): Uni<Map<UUID, SettledAmounts>> = item(
        completed().filter {
            it.loanId.value in loanIds &&
                !it.finishedAt!!.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate().isAfter(asOf)
        }.flatMap { it.lines }.map { it.allocated }.groupBy { it.installmentId }.mapValues { (_, parts) ->
            val zero = Money.zero(parts.first().amount.currency.code)
            fun total(component: RepaymentComponent) =
                parts.filter { it.component == component }.fold(zero) { sum, part -> sum + part.amount }
            SettledAmounts(total(RepaymentComponent.PRINCIPAL), total(RepaymentComponent.INTEREST))
        },
    )

    override fun totalCompletedAfter(loanId: LoanId, since: OffsetDateTime): Uni<BigDecimal> = item(
        completed().filter { it.loanId == loanId && it.finishedAt!!.isAfter(since) }.sumOf { it.amount.amount },
    )

    override fun loansWithRepayments(loanIds: Collection<UUID>): Uni<Set<UUID>> = item(
        rows.values.filter { it.loanId.value in loanIds && it.status != RepaymentStatus.REFUSED }
            .map { it.loanId.value }.toSet(),
    )
}
