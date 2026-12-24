// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.application.usecase

import com.openbank.lending.domain.model.ComponentAmounts
import com.openbank.lending.domain.model.LegacyRepaymentDecision
import com.openbank.lending.domain.model.RepaymentComponent
import com.openbank.lending.domain.model.RepaymentShadowInput
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.product.ir.AccountingClass
import com.openbank.libs.product.ir.Action
import com.openbank.libs.product.ir.EventKind
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.LoanDue
import com.openbank.libs.product.ir.Posting
import com.openbank.libs.product.ir.PostingAttribute
import com.openbank.libs.product.ir.PostingDirection
import com.openbank.libs.product.ir.PostingLine
import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductClock
import com.openbank.libs.product.ir.ProductEvent
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import java.math.BigDecimal

/** The IR decided the repayment again. [diverged] names what differs; empty means the two agree. */
data class RepaymentShadowResult(val ruleId: String, val diverged: List<String>)

/**
 * Decides a captured repayment again with the product IR and compares per component (ADR-0352 §6). Pure.
 * One repayment is one decision, whatever the number of components, so it yields one result.
 */
class RepaymentShadowComparator(private val interpreter: ProductInterpreter) {

    /**
     * Null when the revision has no repayment rule to compare with.
     *
     * @throws com.openbank.libs.product.ir.ProductEvaluationException when the IR cannot decide the input
     */
    fun compare(revision: ProductRevisionIr, input: RepaymentShadowInput): RepaymentShadowResult? {
        val rule = revision.hooks[Hook.PRE_POSTING].orEmpty().singleOrNull { it.action == Action.AllocateRepayment }
        if (revision.repayment == null || rule == null) return null
        val instructions = interpreter.evaluate(
            revision,
            ProductState(
                currency = input.currency,
                // Not a deposit: there is no balance, and [unsuppliedRepaymentFacts] refuses a rule that reads one.
                balance = BigDecimal.ZERO,
                openedOn = input.businessDate,
                loanDue = LoanDue(
                    fees = input.due.fees,
                    penalty = input.due.penalty,
                    interest = input.due.interest,
                    principal = input.due.principal,
                ),
            ),
            ProductEvent(
                Hook.PRE_POSTING,
                posting = Posting(EventKind.TRANSFER_IN, PostingDirection.CREDIT, input.amount),
            ),
            ProductClock(input.businessDate.atStartOfDay(BANK_ZONE).toInstant(), BANK_ZONE),
        )
        val reject = instructions.filterIsInstance<Instruction.Reject>().firstOrNull()
        return when (val legacy = input.decision) {
            is LegacyRepaymentDecision.Split ->
                if (reject != null) {
                    RepaymentShadowResult(reject.ruleId, listOf(DECISION))
                } else {
                    RepaymentShadowResult(rule.ruleId, differences(instructions, legacy.paid))
                }
            LegacyRepaymentDecision.ExceedsDue -> when {
                reject == null -> RepaymentShadowResult(rule.ruleId, listOf(DECISION))
                // Refused for another reason is another decision, not the same one.
                reject.reasonCode != ProductInterpreter.REPAYMENT_EXCEEDS_DUE ->
                    RepaymentShadowResult(reject.ruleId, listOf(DECISION))
                else -> RepaymentShadowResult(reject.ruleId, emptyList())
            }
        }
    }

    private fun differences(instructions: List<Instruction>, paid: ComponentAmounts): List<String> {
        val lines = instructions.filterIsInstance<Instruction.Post>().flatMap { it.lines }
        val components = RepaymentComponent.entries.filter { component ->
            val ir = lines.filter { it.isCreditOf(component) }.fold(BigDecimal.ZERO) { sum, line -> sum + line.amount }
            ir.compareTo(paid.of(component)) != 0
        }.map { it.name }
        // Money the IR moves and lending does not (a fee on the repayment, say) is a difference as well.
        val known = lines.all { line ->
            line.isSettlementDebit() || RepaymentComponent.entries.any { line.isCreditOf(it) }
        }
        return if (known) components else components + OTHER_POSTING
    }

    private fun PostingLine.isCreditOf(component: RepaymentComponent) =
        direction == PostingDirection.CREDIT && accountingClass == receivableOf(component)

    private fun PostingLine.isSettlementDebit() =
        direction == PostingDirection.DEBIT && accountingClass == AccountingClass.SETTLEMENT

    /** Lending's component to the IR's receivable, spelled out: the two vocabularies are separate types. */
    private fun receivableOf(component: RepaymentComponent): AccountingClass = when (component) {
        RepaymentComponent.FEES -> AccountingClass.LOAN_FEE_RECEIVABLE
        RepaymentComponent.PENALTY -> AccountingClass.LOAN_PENALTY_RECEIVABLE
        RepaymentComponent.INTEREST -> AccountingClass.LOAN_INTEREST_RECEIVABLE
        RepaymentComponent.PRINCIPAL -> AccountingClass.LOAN_PRINCIPAL_RECEIVABLE
    }

    companion object {
        /** One side took the money and the other refused it. */
        const val DECISION = "DECISION"
        const val OTHER_POSTING = "OTHER_POSTING"
        private val BANK_ZONE = AccountingClock.BANK_ZONE
    }
}

/**
 * The facts the revision's `prePosting` rules read and lending does not supply. Evaluated anyway they would
 * answer from an empty history or a zero balance, and a wrong answer could pass for agreement.
 */
internal fun ProductRevisionIr.unsuppliedRepaymentFacts(): Set<String> =
    hooks[Hook.PRE_POSTING].orEmpty().mapNotNull { it.whenPredicate }.flatMapTo(mutableSetOf()) { it.unsupplied() }

/** Exhaustive on purpose (no `else`): a new predicate kind must be classified here or this does not compile. */
private fun Predicate.unsupplied(): List<String> = when (this) {
    is Predicate.Comparison -> listOf(attribute.name)
    is Predicate.PostingComparison -> when (attribute) {
        PostingAttribute.POSTING_AMOUNT -> emptyList()
        PostingAttribute.PROJECTED_BALANCE -> listOf(attribute.name)
    }
    is Predicate.NoEvents, is Predicate.CountEvents, is Predicate.SumEvents -> listOf("EVENT_HISTORY")
    is Predicate.BalanceMin -> listOf("BALANCE_HISTORY")
    is Predicate.And -> operands.flatMap { it.unsupplied() }
    is Predicate.Or -> operands.flatMap { it.unsupplied() }
    is Predicate.Not -> operand.unsupplied()
}
