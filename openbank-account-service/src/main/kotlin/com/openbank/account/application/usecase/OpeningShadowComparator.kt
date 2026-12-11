// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.usecase

import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.HookRule
import com.openbank.libs.product.ir.Instruction
import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductClock
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.product.ir.ProductEvent
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.ProductState
import java.math.BigDecimal
import java.time.ZoneOffset

/** The outcome of holding one legacy opening decision against one `onOpen` rule of the product IR. */
sealed interface OpeningShadowResult {
    /** Re-decided by rule [ruleId]; [diverged] when the IR would refuse an opening the legacy path allowed. */
    data class Compared(val ruleId: String, val diverged: Boolean, val reasonCode: String? = null) :
        OpeningShadowResult

    /** A construct the opening state cannot decide faithfully (an attribute account does not know at opening). */
    data class Unmapped(val what: String) : OpeningShadowResult
}

/**
 * Re-decides one committed account opening with the pure product interpreter (ADR-0352 §3, §9 shadow).
 * Pure: the interpreter, the frozen legacy opening and nothing else; no I/O, no clock of its own.
 *
 * Mapping, stated because a wrong mapping reads as divergence:
 * - the legacy decision is ALLOW (only committed openings are observed);
 * - the IR decision is the `onOpen` hook evaluated on a freshly opened account: zero balance, no
 *   event history, opened on the account's own `opened_at` date (UTC). An [Instruction.Reject] means
 *   the IR would refuse the opening; anything else (Schedule, Notify, Post, Reprice) means it allows;
 * - agreement is recorded per `onOpen` rule that ran: rules before a reject agree, the rejecting rule
 *   diverges, rules after it never ran and are not reported.
 *
 * Not comparable, never silently compared: a currency other than the account's, and a rule gated by a
 * [Predicate.Comparison] (customer attributes such as segment or turnover, which the opening state does
 * not carry) or a [Predicate.PostingComparison] (no posting exists at opening). An empty `onOpen` hook
 * compares nothing, and nothing compared never reads as agreement.
 *
 * Note: the IR v1 parser admits REJECT on `prePosting` only, so a verified revision cannot carry an
 * `onOpen` reject today; the reject branch exists so a later IR version cannot diverge unobserved.
 */
class OpeningShadowComparator(private val interpreter: ProductInterpreter) {

    fun compare(revision: ProductRevisionIr, legacy: ShadowLegacyOpening): List<OpeningShadowResult> {
        if (!revision.currency.equals(legacy.currency, ignoreCase = true)) {
            return listOf(OpeningShadowResult.Unmapped("currency"))
        }
        val rules = revision.hooks[Hook.ON_OPEN].orEmpty()
        val unmapped = rules.filter { r -> r.whenPredicate?.let(::needsUnknownState) == true }
        if (unmapped.isNotEmpty()) return unmapped.map { OpeningShadowResult.Unmapped("predicate:${it.ruleId}") }
        if (rules.isEmpty()) return emptyList()
        val openedOn = legacy.openedAt.atZone(ZoneOffset.UTC).toLocalDate()
        val state = ProductState(currency = legacy.currency, balance = BigDecimal.ZERO, openedOn = openedOn)
        val out = interpreter.evaluate(
            revision,
            state,
            ProductEvent(Hook.ON_OPEN),
            ProductClock(legacy.openedAt, ZoneOffset.UTC),
        )
        if (out.filterIsInstance<Instruction.Post>().any { !it.isBalancedPerCurrency() }) {
            throw ProductEvaluationException("onOpen produced an unbalanced Post")
        }
        val reject = out.filterIsInstance<Instruction.Reject>().firstOrNull()
        return results(rules, reject)
    }

    private fun results(rules: List<HookRule>, reject: Instruction.Reject?): List<OpeningShadowResult> {
        if (reject == null) return rules.map { OpeningShadowResult.Compared(it.ruleId, diverged = false) }
        val upTo = rules.indexOfFirst { it.ruleId == reject.ruleId }
        if (upTo < 0) return listOf(OpeningShadowResult.Unmapped("reject-rule"))
        return rules.take(upTo).map { OpeningShadowResult.Compared(it.ruleId, diverged = false) } +
            OpeningShadowResult.Compared(reject.ruleId, diverged = true, reasonCode = reject.reasonCode)
    }

    private fun needsUnknownState(p: Predicate): Boolean = when (p) {
        is Predicate.Comparison, is Predicate.PostingComparison -> true
        is Predicate.And -> p.operands.any(::needsUnknownState)
        is Predicate.Or -> p.operands.any(::needsUnknownState)
        is Predicate.Not -> needsUnknownState(p.operand)
        is Predicate.NoEvents, is Predicate.CountEvents, is Predicate.SumEvents, is Predicate.BalanceMin -> false
    }
}
