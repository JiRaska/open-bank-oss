// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.port.out

import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.InterestAccrual
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.RoundingPolicy
import io.smallrye.mutiny.Uni
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.UUID

/**
 * Which path decides interest's amounts (ADR-0352 §9, "shadow, then switch"). Every method answers
 * `null` when the legacy arithmetic decides: always in `shadow` mode, and under `ir` for a decision no
 * signed revision governs (an operator rate override, an unpinned account). Under `ir` an amount the
 * IR governs but cannot decide fails with [ProductIrDecisionRefusedException]: it is never decided by
 * the legacy path instead.
 */
interface InterestIrDecisionPort {
    /** The accrual amount (scale 6) for [request], accrued under rate config [configId]. */
    fun accrualAmount(request: AccrualRequest, configId: UUID): Uni<BigDecimal?>

    /**
     * The gross capitalised amount (currency scale) of a set whose raw accruals sum to [totalAccrued] and were
     * accrued under the rate configs [configIds]. Only a set accrued entirely under the pinned revision's config
     * is the revision's decision; any other set (an operator override anywhere in it) answers null.
     */
    fun capitalisationGross(
        accountId: UUID,
        productId: String,
        currency: String,
        periodTo: LocalDate,
        totalAccrued: BigDecimal,
        configIds: Set<UUID>,
    ): Uni<BigDecimal?>

    companion object {
        /** Shadow mode: the legacy arithmetic decides everything; the IR is compared off the posting path. */
        val LEGACY = object : InterestIrDecisionPort {
            override fun accrualAmount(request: AccrualRequest, configId: UUID): Uni<BigDecimal?> =
                Uni.createFrom().nullItem()

            override fun capitalisationGross(
                accountId: UUID,
                productId: String,
                currency: String,
                periodTo: LocalDate,
                totalAccrued: BigDecimal,
                configIds: Set<UUID>,
            ): Uni<BigDecimal?> = Uni.createFrom().nullItem()
        }
    }
}

/**
 * The IR governs this amount and could not decide it; [reason] is `PRODUCT_IR_<cause>` (an unmapped construct
 * carries its name, e.g. `PRODUCT_IR_RULE_UNMAPPED:bonus`). Fail-closed, counted, never decided by legacy.
 *
 * [deterministic]: the same revision and input refuse the same way on every attempt (an unmapped construct, a
 * currency mismatch, an evaluation error, a revision preflighted as not eligible for `ir`). A retry cannot
 * change it, so the daily run counts it as `IR_REFUSED` (alerted, nothing posted) instead of holding the
 * accounting day forever. A transient refusal (not preloaded yet, verifier unavailable, an identity
 * mismatch to investigate) is not deterministic and fails the account like any other accrual failure.
 */
class ProductIrDecisionRefusedException(
    val reason: String,
    val deterministic: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException("product IR refused the decision: $reason", cause)

/**
 * The ADR-0341 pin of one (account, product, currency): the revision, its catalog content hash and its config.
 * [productId] is the interest product the pinned revision's rate config was cached for (null when the snapshot
 * names no config), [currency] the snapshot's currency; both feed the identity guard and the preload probe.
 */
data class PinnedRevisionRef(
    val revisionId: UUID,
    val contentHash: String,
    val configId: UUID?,
    val productId: String? = null,
    val currency: String? = null,
)

/** Reads ADR-0341 pins with the snapshot each names. Reactive: the decision runs inside the accrual transaction. */
interface PinnedRevisionRefPort {
    /** The pin of (account, product, currency) with its snapshot, or null when unpinned or the snapshot is missing. */
    fun find(accountId: UUID, productId: String, currency: String): Uni<PinnedRevisionRef?>

    /** Every distinct pinned revision with its snapshot, at most [limit]: what the IR decision path must preload. */
    suspend fun pinnedRevisions(limit: Int): List<PinnedRevisionRef>
}

/** The IR's accrual amount where it governs, else the legacy `balance × dailyRate` at scale 6. */
internal fun InterestIrDecisionPort?.accrualOr(
    request: AccrualRequest,
    configId: UUID,
    dailyRate: BigDecimal,
): Uni<BigDecimal> = (this ?: InterestIrDecisionPort.LEGACY).accrualAmount(request, configId).map {
    it ?: request.balance.multiply(dailyRate).setScale(ACCRUAL_SCALE, RoundingMode.HALF_UP)
}

/**
 * The gross of one capitalisation. A retried claim ([alreadyClaimed]) replays the gross frozen with the claim
 * (`claimed_gross_amount`, same pattern as the tax profile, #1355), so a mode change or a refusal between the
 * crashed attempt and the retry can neither change the amount nor stall the recovery; neither the IR nor the
 * legacy rounding is consulted. A fresh claim, or a claim committed before the column existed, decides now:
 * the IR's gross where it governs, else the legacy ledger-posting rounding of the raw sum.
 */
internal fun InterestIrDecisionPort?.claimGross(
    accountId: UUID,
    productId: String,
    ccy: CurrencyCode,
    periodTo: LocalDate,
    accruals: List<InterestAccrual>,
    alreadyClaimed: Boolean,
): Uni<BigDecimal> {
    val frozen = if (alreadyClaimed) accruals.firstNotNullOfOrNull { it.claimedGrossAmount } else null
    if (frozen != null) return Uni.createFrom().item(frozen)
    val total = accruals.fold(BigDecimal.ZERO) { acc, a -> acc + a.accruedAmount }
    return (this ?: InterestIrDecisionPort.LEGACY)
        .capitalisationGross(accountId, productId, ccy.code, periodTo, total, accruals.map { it.configId }.toSet())
        .map { it ?: RoundingPolicy.LEDGER_POSTING.round(total, ccy) }
}

private const val ACCRUAL_SCALE = 6
