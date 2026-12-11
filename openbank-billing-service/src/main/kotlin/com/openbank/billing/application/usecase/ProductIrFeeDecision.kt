// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.application.usecase

import com.openbank.billing.domain.ProductShadowInput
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
class IrFeeDecider(private val resolver: VerifiedRevisionResolver, private val comparator: FeeShadowComparator) :
    ProductIrFeeDecision {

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
                is FeeShadowResult.UnknownInput -> return refused(ShadowNotComparable.INPUT_UNKNOWN)
            }
        }
        return IrFeeOutcome.Decided(revision.productCode, charges)
    }

    private fun refused(reason: ShadowNotComparable, retry: Boolean = false) =
        IrFeeOutcome.Refused("PRODUCT_IR_${reason.name}", retry)
}

/** `decision-mode: ir` refused an assessment ([reason] = `PRODUCT_IR_<cause>`); thrown so nothing is persisted. */
class ProductIrFeeRefusedException(val reason: String) :
    IllegalStateException("product IR refused the assessment: $reason")
