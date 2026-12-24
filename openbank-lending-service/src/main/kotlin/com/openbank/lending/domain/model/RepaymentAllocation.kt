// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain.model

import com.openbank.libs.domain.money.Money
import java.time.LocalDate
import java.util.UUID

/**
 * What a repayment can settle: the loan pack's closed `allocationOrder` vocabulary (ADR-0264).
 *
 * Lending charges no loan fee and no penalty today, so [FEES] and [PENALTY] never have anything due.
 * They exist because a catalog revision may name them, and a pinned order must be kept as published.
 */
enum class RepaymentComponent {
    FEES,
    PENALTY,
    INTEREST,
    PRINCIPAL,
    ;

    companion object {
        /** The order for a loan that pins none: not originated from a catalog revision, or before pinning. */
        val DEFAULT_ORDER: List<RepaymentComponent> = listOf(FEES, PENALTY, INTEREST, PRINCIPAL)

        /** An order as published or stored: at least one component, each named once. */
        fun orderOf(names: List<String>): List<RepaymentComponent> {
            val order = names.map { name ->
                requireNotNull(entries.firstOrNull { it.name == name }) { "Unknown repayment component '$name'" }
            }
            require(order.isNotEmpty()) { "A repayment allocation order names at least one component" }
            require(order.toSet().size == order.size) { "A repayment allocation order names a component once" }
            return order
        }
    }
}

/** The unpaid part of one component of one installment that has fallen due. */
data class DueComponent(
    val installmentId: UUID,
    val installmentNumber: Int,
    val dueDate: LocalDate,
    val component: RepaymentComponent,
    val outstanding: Money,
)

/** The part of a repayment that settles one component of one installment. */
data class AllocatedComponent(
    val installmentId: UUID,
    val installmentNumber: Int,
    val component: RepaymentComponent,
    val amount: Money,
)

/** The money offered is more than the pinned order can settle today; nothing of it may be taken. */
class RepaymentExceedsDueException(val offered: Money, val payable: Money) :
    IllegalStateException("Repayment of $offered exceeds the $payable that is due")

/** Pure repayment allocation (ADR-0264 phase D). No I/O and no clock: the caller supplies the day. */
object RepaymentAllocation {

    /** The unpaid part, per component, of every installment due on or before [asOf]. */
    fun dueOn(asOf: LocalDate, installments: List<LoanInstallment>): List<DueComponent> = installments
        .filter { !it.paid && !it.dueDate.isAfter(asOf) }
        .flatMap { row ->
            listOf(
                RepaymentComponent.INTEREST to row.outstandingInterest(),
                RepaymentComponent.PRINCIPAL to row.outstandingPrincipal(),
            ).map { (component, amount) -> DueComponent(row.id, row.number, row.dueDate, component, amount) }
        }
        .filter { it.outstanding.isPositive() }

    /**
     * Splits [amount] over [due] by walking [order]: a component is settled across ALL due
     * installments, oldest first, before the next component gets anything. A component that is not in
     * [order] is never paid, so it does not count towards what can be paid either.
     *
     * @throws RepaymentExceedsDueException when [amount] is more than the ordered components have due
     */
    fun allocate(amount: Money, due: List<DueComponent>, order: List<RepaymentComponent>): List<AllocatedComponent> {
        require(amount.isPositive()) { "Repayment amount must be positive" }
        val walk = order.flatMap { component ->
            due.filter { it.component == component && it.outstanding.isPositive() }
                .sortedWith(compareBy({ it.dueDate }, { it.installmentNumber }))
        }
        val payable = walk.fold(Money.zero(amount.currency.code)) { total, item -> total + item.outstanding }
        if (amount > payable) throw RepaymentExceedsDueException(amount, payable)
        var left = amount
        return walk.mapNotNull { item ->
            val part = if (left < item.outstanding) left else item.outstanding
            left -= part
            if (part.isPositive()) {
                AllocatedComponent(item.installmentId, item.installmentNumber, item.component, part)
            } else {
                null
            }
        }
    }
}

/** The principal and interest settled on one installment. */
data class SettledAmounts(val principal: Money, val interest: Money)

/** How a repayment was asked for; idempotency keys of the two never meet. */
enum class RepaymentSource {
    /** `POST /loans/{id}/repayments`: an amount, split by the loan's allocation order. */
    AMOUNT,

    /** `POST /loans/{id}/installments/{installmentId}/repay`: all that is left of one installment. */
    INSTALLMENT,
}

enum class RepaymentStatus {
    /** The split is committed; the debit or a posting may or may not have happened. Retry the same key. */
    PENDING,

    /** Debited, posted and settled on the schedule. */
    COMPLETED,

    /** Definitively not debited; nothing was posted and the amount is due again. */
    REFUSED,
}
