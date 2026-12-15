// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.application.usecase

import com.openbank.billing.domain.ProductShadowInput
import com.openbank.libs.product.WaiveAttribute
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.Predicate
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import org.jboss.logging.Logger
import java.math.BigDecimal
import kotlin.coroutines.cancellation.CancellationException

/** What the product IR decided for one assessment's fees, or why it could not decide them. */
sealed interface IrFeeOutcome {
    /** Every fee was decided by the IR: [charges] maps `feeId` to the amount charged (zero is a waiver). */
    data class Decided(val productCode: String, val charges: Map<String, BigDecimal>) : IrFeeOutcome

    /** The IR could not decide every fee; the assessment is skipped with [reason], never billed on legacy. */
    /** [retry]: the cause is transient (verifier, catalog, a resolution fault): the next run may decide it. */
    data class Refused(val reason: String, val retry: Boolean = false) : IrFeeOutcome
}

/**
 * Which path decides billing's fees (ADR-0352 §9, "shadow, then switch"). [LegacyDecides] is the
 * default: the IR is only compared, asynchronously. [IrFeeDecider] makes the IR the only decision path.
 */
fun interface ProductIrFeeDecision {
    /** Null when the legacy path decides; otherwise the IR's decision for [input]. */
    suspend fun decide(input: ProductShadowInput): IrFeeOutcome?

    companion object {
        /** Shadow mode: the legacy FeeAssessmentService decides, the IR is compared off the request path. */
        val LegacyDecides = ProductIrFeeDecision { null }
    }
}

/**
 * The IR as billing's decision path (ADR-0352 §9 phase 3 switch). For one assessment it loads the
 * pinned revision through the same [VerifiedRevisionResolver] the shadow comparator trusts, re-decides
 * every fee with the same [FeeShadowComparator] mapping, and returns the IR's charge per fee.
 *
 * Fail-closed, never a fallback: a revision that is unavailable, unsigned, carries no IR, or a fee the
 * IR cannot decide (an unmapped fee on either side, an unknown input, an evaluation error) refuses the
 * whole assessment with a reason. Billing then fails that assessment without persisting it (counted by
 * reason, retried by the next run) — so a fee is either charged as the signed revision says or
 * not charged at all, and it is never decided by the code the switch retired.
 *
 * An IR-only fee (one the IR charges that the catalog terms do not list) refuses too: charging it would
 * need a fee name and an accounting class only the catalog terms carry.
 */
class IrFeeDecider(
    private val resolver: VerifiedRevisionResolver,
    private val comparator: FeeShadowComparator,
    /** Facts billing has no read port for; a revision whose billing rules read one is refused up front. */
    private val unsuppliedFacts: Set<String> = BILLING_UNSUPPLIED_FACTS,
) : ProductIrFeeDecision {

    @Suppress("TooGenericExceptionCaught")
    override suspend fun decide(input: ProductShadowInput): IrFeeOutcome {
        // Any fault while resolving (local copy store, catalog, loader) is a named refusal, never an escape.
        val resolution = try {
            resolver.resolve(input)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            Logger.getLogger(IrFeeDecider::class.java).warn("product IR resolution failed; assessment refused", e)
            return IrFeeOutcome.Refused("PRODUCT_IR_RESOLUTION_FAILED", retry = true)
        }
        val revision = when (val resolved = resolution) {
            is VerifiedRevisionResolver.Resolution.Refused -> return refused(resolved.reason, resolved.retry)
            is VerifiedRevisionResolver.Resolution.Loaded -> resolved.revision
        }
        val unsupported = revision.billingFacts().intersect(unsuppliedFacts)
        if (unsupported.isNotEmpty()) {
            Logger.getLogger(IrFeeDecider::class.java)
                .warnf("product %s reads facts billing never supplies %s; refused", revision.productCode, unsupported)
            return IrFeeOutcome.Refused(IR_FACT_UNSUPPORTED)
        }
        val results = try {
            comparator.compare(revision, input)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // A ProductEvaluationException included: any evaluation fault refuses the assessment, logged with its cause.
            Logger.getLogger(IrFeeDecider::class.java).warn("product IR evaluation failed; assessment refused", e)
            return refused(ShadowNotComparable.IR_EVALUATION_FAILED)
        }
        val charges = LinkedHashMap<String, BigDecimal>()
        for (r in results) {
            when (r) {
                is FeeShadowResult.Compared -> charges[r.feeId] = r.irCharged
                is FeeShadowResult.Unmapped -> return refused(ShadowNotComparable.RULE_UNMAPPED)
                // A failed balance READ is an outage, not an absent fact: retried, never a persisted skip.
                // Conservative: any unknown input while the balance was unavailable is treated as the outage.
                is FeeShadowResult.UnknownInput -> return if (input.balanceUnavailable) {
                    IrFeeOutcome.Refused(IR_BALANCE_UNAVAILABLE, retry = true)
                } else {
                    refused(ShadowNotComparable.INPUT_UNKNOWN)
                }
            }
        }
        return IrFeeOutcome.Decided(revision.productCode, charges)
    }

    private fun refused(reason: ShadowNotComparable, retry: Boolean = false) =
        IrFeeOutcome.Refused("PRODUCT_IR_${reason.name}", retry)
}

internal const val IR_FACT_UNSUPPORTED = "PRODUCT_IR_FACT_UNSUPPORTED"
internal const val IR_BALANCE_UNAVAILABLE = "PRODUCT_IR_BALANCE_UNAVAILABLE"

/**
 * No read port supplies these to billing yet: RestAccountContextPort leaves turnover, pocket balance and
 * segment null for every account, and no event or balance history is captured, so the comparator answers
 * every history predicate (NoEvents, CountEvents, SumEvents, BalanceMin) as unknown. A scheduled run has
 * no posting either, so a PostingComparison is unsupplied too.
 */
val BILLING_UNSUPPLIED_FACTS: Set<String> = setOf(
    WaiveAttribute.MONTHLY_TURNOVER.name,
    WaiveAttribute.AGGREGATE_POCKET_BALANCE.name,
    WaiveAttribute.SEGMENT.name,
    EVENT_HISTORY,
    BALANCE_HISTORY,
    POSTING,
)
private const val EVENT_HISTORY = "EVENT_HISTORY"
private const val BALANCE_HISTORY = "BALANCE_HISTORY"
private const val POSTING = "POSTING"

/** Every fact the billing-relevant parts of the IR can read: scheduled guards, fee waivers, interest bonus. */
internal fun ProductRevisionIr.billingFacts(): Set<String> {
    val predicates = hooks[Hook.SCHEDULED].orEmpty().mapNotNull { it.whenPredicate } +
        fees.mapNotNull { it.waiver } + listOfNotNull(interest?.bonus?.predicate)
    return predicates.flatMapTo(mutableSetOf()) { it.attributes() }
}

/** Exhaustive on purpose (no `else`): a new predicate kind must be classified here or this fails to compile. */
private fun Predicate.attributes(): List<String> = when (this) {
    is Predicate.Comparison -> listOf(attribute.name)
    // Billing decides in a SCHEDULED run with no posting, where the evaluator answers false for a posting
    // predicate: a guard or waiver reading one would silently skip or waive. Unsupplied, refused up front.
    is Predicate.PostingComparison -> listOf(POSTING)
    is Predicate.NoEvents, is Predicate.CountEvents, is Predicate.SumEvents -> listOf(EVENT_HISTORY)
    is Predicate.BalanceMin -> listOf(BALANCE_HISTORY)
    is Predicate.And -> operands.flatMap { it.attributes() }
    is Predicate.Or -> operands.flatMap { it.attributes() }
    is Predicate.Not -> operand.attributes()
}

/** `decision-mode: ir` refused an assessment ([reason] = `PRODUCT_IR_<cause>`); thrown so nothing is persisted. */
class ProductIrFeeRefusedException(val reason: String) :
    IllegalStateException("product IR refused the assessment: $reason")
