// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.CashDebit
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.PendingRepayments
import com.openbank.lending.domain.model.LoanExit
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.product.ir.RepaymentComponent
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

    private val debitAttempts = mutableMapOf<UUID, Int>()
    private val voids = mutableSetOf<LoanId>()

    override fun startDebit(id: UUID, accountId: UUID): Uni<UUID?> {
        val row = rows.getValue(id)
        if (row.status != RepaymentStatus.PENDING || row.debitConfirmedAt != null) return item(null)
        val bound = row.debitAccountId ?: accountId
        debitAttempts.merge(id, 1, Int::plus)
        rows[id] = row.copy(debitAccountId = bound)
        return item(bound)
    }

    override fun confirmDebit(id: UUID, at: OffsetDateTime): Uni<Int> {
        val row = rows.getValue(id)
        if (row.status != RepaymentStatus.PENDING || row.debitConfirmedAt != null) return item(0)
        rows[id] = row.copy(debitConfirmedAt = at)
        return item(1)
    }

    override fun claimForRecovery(now: OffsetDateTime, next: OffsetDateTime, limit: Int): Uni<List<LoanRepayment>> =
        item(rows.values.filter { it.status == RepaymentStatus.PENDING }.take(limit))

    override fun pendingBacklog(): Uni<PendingRepayments> {
        val pending = rows.values.filter { it.status == RepaymentStatus.PENDING }
        return item(PendingRepayments(pending.size.toLong(), pending.minOfOrNull { it.requestedAt }))
    }

    override fun startVoid(loanId: LoanId, voidRequestId: UUID, at: OffsetDateTime): Uni<Unit> {
        voids += loanId
        return item(Unit)
    }

    override fun voidsStarted(loanIds: Collection<UUID>): Uni<Set<UUID>> =
        item(voids.map { it.value }.filter { it in loanIds }.toSet())

    val exits = linkedMapOf<LoanId, LoanExit>()

    override fun findOpenExit(loanId: LoanId): Uni<LoanExit?> = item(exits[loanId]?.takeIf { it.completedAt == null })

    override fun startExit(exit: LoanExit): Uni<LoanExit> {
        check(exits.putIfAbsent(exit.loanId, exit) == null)
        return item(exit)
    }

    override fun completeExit(loanId: LoanId, at: OffsetDateTime): Uni<Int> {
        val open = exits[loanId]?.takeIf { it.completedAt == null } ?: return item(0)
        exits[loanId] = open.copy(completedAt = at)
        return item(1)
    }

    /** Loans whose disbursement credit never got through. */
    val unpaid = mutableSetOf<LoanId>()
    private val cashDebits = mutableMapOf<LoanId, CashDebit>()

    override fun isDisbursementConfirmed(loanId: LoanId): Uni<Boolean> = item(loanId !in unpaid)

    override fun findCashDebit(loanId: LoanId): Uni<CashDebit?> =
        item(cashDebits[loanId]?.takeIf { exits[loanId]?.completedAt == null })

    override fun startCashDebit(loanId: LoanId, accountId: UUID): Uni<CashDebit?> {
        if (exits[loanId]?.completedAt != null) return item(null)
        return item(cashDebits.getOrPut(loanId) { CashDebit(accountId, UUID.randomUUID()) })
    }

    override fun refuseCashDebit(loanId: LoanId, nonce: UUID, nextRecoveryAt: OffsetDateTime): Uni<Int> {
        if (cashDebits[loanId]?.nonce != nonce) return item(0)
        cashDebits.remove(loanId)
        return item(1)
    }

    override fun claimExitsForRecovery(now: OffsetDateTime, next: OffsetDateTime, limit: Int): Uni<List<LoanExit>> =
        item(exits.values.filter { it.completedAt == null }.take(limit))

    override fun openExitBacklog(): Uni<PendingRepayments> {
        val open = exits.values.filter { it.completedAt == null }
        return item(PendingRepayments(open.size.toLong(), open.minOfOrNull { it.requestedAt }))
    }

    override fun complete(id: UUID, at: OffsetDateTime): Uni<Int> =
        finish(id) { it.copy(status = RepaymentStatus.COMPLETED, finishedAt = at) }

    override fun refuse(id: UUID, code: String, reason: String, at: OffsetDateTime, maxDebitAttempts: Int): Uni<Int> =
        if (rows.getValue(id).debitConfirmedAt != null || (debitAttempts[id] ?: 0) > maxDebitAttempts) {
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

    override fun settledAfter(loanId: LoanId, since: OffsetDateTime): Uni<Map<RepaymentComponent, BigDecimal>> = item(
        completed().filter { it.loanId == loanId && it.finishedAt!!.isAfter(since) }
            .flatMap { it.lines }.map { it.allocated }.groupBy { it.component }
            .mapValues { (_, parts) -> parts.sumOf { it.amount.amount } },
    )

    override fun loansWithRepayments(loanIds: Collection<UUID>): Uni<Set<UUID>> = item(
        rows.values.filter { it.loanId.value in loanIds && it.status != RepaymentStatus.REFUSED }
            .map { it.loanId.value }.toSet(),
    )
}
