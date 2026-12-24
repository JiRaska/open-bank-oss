// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.domain.model.ComponentAmounts
import com.openbank.lending.domain.model.DueComponent
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.Loan
import com.openbank.lending.domain.model.LoanInstallment
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentAllocation
import com.openbank.lending.domain.model.RepaymentExceedsDueException
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.exactMinorUnits
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.money.Money
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.util.UUID
import org.jboss.logging.Logger

/**
 * Freezes what lending decided about a repayment, for the product-IR shadow (ADR-0352 phase 3).
 *
 * It adds exactly one way for a repayment to fail: the insert itself, which commits with the repayment. An
 * input that cannot even be built is counted as `input_unknown` and the repayment goes on without it.
 */
@ApplicationScoped
class RepaymentShadowCapture(
    private val queue: RepaymentShadowQueuePort,
    private val clock: Clock,
    meters: MeterRegistry,
) {
    private val recorder = ProductShadowRecorder(meters, SHADOW_CONSUMER)
    private val log = Logger.getLogger(RepaymentShadowCapture::class.java)

    /** Inside the transaction that creates [repayment]; [schedule] is the one its split was computed on. */
    fun committed(loan: Loan, repayment: LoanRepayment, schedule: List<LoanInstallment>): Uni<Unit> {
        val input = build(loan) {
            val lines = repayment.lines.map { it.allocated }
            RepaymentShadowInput(
                id = Ids.newId(),
                loanId = loan.id.value,
                repaymentId = repayment.id,
                source = repayment.source,
                pin = loan.productIr,
                businessDate = repayment.businessDate,
                currency = repayment.amount.currency.code,
                amount = repayment.amount.minorUnits(),
                due = RepaymentAllocation.dueOn(repayment.businessDate, schedule).perComponent(repayment.amount),
                decision = LegacyRepaymentDecision.Split(
                    ComponentAmounts.build { component ->
                        lines.filter { it.component == component }.map { it.amount }.total(repayment.amount)
                    },
                ),
            )
        } ?: return Uni.createFrom().item(Unit)
        return queue.enqueue(input).invoke { _ -> recorder.inputQueued() }.replaceWith(Unit)
    }

    /**
     * The input for a repayment lending refuses because it is more than is due; null for any other refusal.
     * Pure: the refusal rolls its transaction back, so [refused] stores this afterwards.
     */
    fun refusal(
        loan: Loan,
        schedule: List<LoanInstallment>,
        amount: Money,
        idempotencyKey: String,
    ): RepaymentShadowInput? = build(loan) {
        val today = AccountingClock.bank(clock).today()
        val due = RepaymentAllocation.dueOn(today, schedule)
        try {
            RepaymentAllocation.allocate(amount, due, loan.allocationOrder ?: RepaymentAllocation.DEFAULT_ORDER)
            null
        } catch (expected: RepaymentExceedsDueException) {
            log.debugf(expected, "loan %s: refusal captured for the product-IR shadow", loan.id.value)
            RepaymentShadowInput(
                // The same refused request sent again is the same decision, not more evidence.
                id = UUID.nameUUIDFromBytes("${loan.id.value}|$today|$amount|$idempotencyKey".toByteArray()),
                loanId = loan.id.value,
                repaymentId = null,
                source = RepaymentSource.AMOUNT,
                pin = loan.productIr,
                businessDate = today,
                currency = amount.currency.code,
                amount = amount.minorUnits(),
                due = due.perComponent(amount),
                decision = LegacyRepaymentDecision.ExceedsDue,
            )
        }
    }

    /**
     * Stores a refusal in its own transaction, after the refused one is gone. Best effort: a failure is
     * logged and dropped, so the caller always gets the refusal itself, and gets it within [REFUSAL_WAIT].
     * An insert slower than that is left to finish: cancelling it would abandon its database session.
     */
    fun refused(input: RepaymentShadowInput?): Uni<Unit> {
        if (input == null) return Uni.createFrom().item(Unit)
        return Uni.createFrom().deferred { queue.enqueue(input) }
            .invoke { new -> if (new) recorder.inputQueued() }
            .replaceWith(Unit)
            .onFailure().recoverWithItem { e: Throwable ->
                log.warnf("product shadow: a refused repayment was not captured (%s)", e.javaClass.simpleName)
                recorder.notComparable(ShadowNotComparable.INPUT_UNKNOWN)
            }
            .memoize().indefinitely()
            .ifNoItem().after(REFUSAL_WAIT).recoverWithItem(Unit)
    }

    @Suppress("TooGenericExceptionCaught") // whatever goes wrong here must not reach the repayment
    private fun build(loan: Loan, input: () -> RepaymentShadowInput?): RepaymentShadowInput? = try {
        input()
    } catch (e: RuntimeException) {
        log.warnf("product shadow: loan %s, input not built (%s)", loan.id.value, e.javaClass.simpleName)
        recorder.notComparable(ShadowNotComparable.INPUT_UNKNOWN)
        null
    }

    private fun List<DueComponent>.perComponent(like: Money) = ComponentAmounts.build { component ->
        filter { it.component == component }.map { it.outstanding }.total(like)
    }

    private fun List<Money>.total(like: Money): BigDecimal =
        fold(Money.zero(like.currency.code)) { sum, part -> sum + part }.minorUnits()

    private fun Money.minorUnits(): BigDecimal = amount.exactMinorUnits(currency)

    private companion object {
        val REFUSAL_WAIT: Duration = Duration.ofSeconds(2)
    }
}

/** The `consumer` label of every `openbank_product_shadow_*` series lending records. */
const val SHADOW_CONSUMER = "lending"
