// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.shadow.ShadowLegacyAccrual
import com.openbank.interest.domain.shadow.ShadowLegacyCapitalization
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.RoundingPolicy
import com.openbank.libs.product.ir.ProductEvaluationException
import com.openbank.libs.product.ir.ProductRevisionIr
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The IR as interest's decision path (ADR-0352 §9 phase 3 switch, §10): the amount comes from the pure
 * interpreter over a signature-verified revision, through exactly the mapping the shadow comparator
 * holds the legacy path to ([InterestShadowComparator]). So a month of zero shadow divergence is
 * evidence about this code, not about a sibling implementation of it.
 *
 * Pure: no I/O, no clock. Whatever the comparator cannot map (a loyalty bonus, a multi-band tier, a
 * missing accrue rule, a missing capitalise
 * rule when anything accrued, a rule shape or rounding the legacy path has no counterpart for, a currency mismatch)
 * or the interpreter refuses throws
 * [ProductIrDecisionRefusedException]; nothing here returns a legacy amount. So does a capitalisation the IR
 * answers with zero although the accrued total rounds to money (#21147): claiming those accruals would
 * settle them for nothing.
 */
class InterestIrDecider(private val comparator: InterestShadowComparator) {

    fun accrual(revision: ProductRevisionIr, revisionId: String, request: AccrualRequest): BigDecimal = decide {
        comparator.compare(
            revision,
            ShadowLegacyAccrual(
                sourceId = NO_SOURCE,
                accountId = request.accountId,
                productId = request.productId,
                currency = request.currency,
                productRevisionId = revisionId,
                pinnedContentHash = null,
                accrualDate = request.accrualDate,
                balance = request.balance,
                accruedAmount = BigDecimal.ZERO,
                decidedByPin = true,
            ),
        )
    }

    fun capitalisation(
        revision: ProductRevisionIr,
        revisionId: String,
        accountId: UUID,
        productId: String,
        currency: String,
        periodTo: LocalDate,
        totalAccrued: BigDecimal,
    ): BigDecimal {
        val gross = decide {
            comparator.compare(
                revision,
                ShadowLegacyCapitalization(
                    sourceId = NO_SOURCE,
                    accountId = accountId,
                    productId = productId,
                    currency = currency,
                    productRevisionId = revisionId,
                    pinnedContentHash = null,
                    periodTo = periodTo,
                    totalAccrued = totalAccrued,
                    grossAmount = BigDecimal.ZERO,
                    taxAmount = BigDecimal.ZERO,
                ),
            )
        }
        if (gross.signum() == 0 && roundsToMoney(currency, totalAccrued)) {
            throw ProductIrDecisionRefusedException("$RULE_UNMAPPED:$ZERO_CAPITALISATION", deterministic = true)
        }
        return gross
    }

    /** Whether the legacy path would post [total]: it rounds to at least one minor unit, of either sign. */
    private fun roundsToMoney(currency: String, total: BigDecimal): Boolean =
        RoundingPolicy.LEDGER_POSTING.round(total, CurrencyCode.of(currency.uppercase())).signum() != 0

    private fun decide(compare: () -> List<InterestShadowResult>): BigDecimal {
        val results = try {
            compare()
        } catch (e: ProductEvaluationException) {
            throw ProductIrDecisionRefusedException(EVALUATION_FAILED, deterministic = true, cause = e)
        }
        // Exactly one mapped decision and nothing unmapped; anything else is not the IR's to decide alone.
        val decided = results.singleOrNull() as? InterestShadowResult.Compared
        if (decided != null) return decided.irAmount
        val unmapped = results.filterIsInstance<InterestShadowResult.Unmapped>().map { it.what }.distinct().sorted()
        // Deterministic: the comparator is pure, so the same revision refuses the same way on every attempt.
        throw ProductIrDecisionRefusedException(
            "$RULE_UNMAPPED:${unmapped.ifEmpty { listOf("ambiguous") }.joinToString("+")}",
            deterministic = true,
        )
    }

    companion object {
        const val RULE_UNMAPPED = "PRODUCT_IR_RULE_UNMAPPED"
        const val ZERO_CAPITALISATION = "zero-capitalisation"
        const val EVALUATION_FAILED = "PRODUCT_IR_IR_EVALUATION_FAILED"

        /** The decision is made before any row exists; the comparator never reads the source id. */
        private val NO_SOURCE: UUID = UUID(0, 0)
    }
}
