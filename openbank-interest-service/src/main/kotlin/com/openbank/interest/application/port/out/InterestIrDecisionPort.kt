// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.port.out

import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.DayCount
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
 * change it, so the daily run counts it apart as `IR_REFUSED` (alerted, nothing posted) and reports it to the
 * ledger as `PRODUCT_IR_REFUSED`, which holds the day: a refused account is never reported complete. The
 * remediation is operator action (back to `shadow`, re-run the date), not a retry. A transient refusal (not preloaded yet, verifier unavailable, an identity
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
 * [annualRate] and [dayCount] are that config's terms, what the legacy path pays: the signed IR must state the same
 * ones, or it is refused (#21147). Null means they could not be read, which is refused too.
 */
data class PinnedRevisionRef(
    val revisionId: UUID,
    val contentHash: String,
    val configId: UUID?,
    val productId: String? = null,
    val currency: String? = null,
    val annualRate: BigDecimal? = null,
    val dayCount: DayCount? = null,
    val use: RevisionUse = RevisionUse.PINNED,
)

/** What a preloaded revision can still decide. */
enum class RevisionUse {
    /** At least one account is pinned to it. */
    PINNED,

    /** Nobody is pinned yet, and the next new account's first accrual pins to it (#21164). */
    OPEN,

    /** Nobody is pinned and its rate has ended: only a re-run of an earlier business date can still pin to it. */
    ENDED,
}

/** Reads ADR-0341 pins with the snapshot each names. Reactive: the decision runs inside the accrual transaction. */
interface PinnedRevisionRefPort {
    /** The pin of (account, product, currency) with its snapshot, or null when unpinned or the snapshot is missing. */
    fun find(accountId: UUID, productId: String, currency: String): Uni<PinnedRevisionRef?>

    /** Every distinct pinned revision with its snapshot, at most [limit]: what the IR decision path must preload. */
    suspend fun pinnedRevisions(limit: Int): List<PinnedRevisionRef>

    /**
     * Every applied revision a first accrual can pin to, at most [limit], as [RevisionUse.OPEN] or, when its rate
     * ended before [on], [RevisionUse.ENDED]. May repeat what [pinnedRevisions] returned; the pinned one wins.
     */
    suspend fun firstUseRevisions(limit: Int, on: LocalDate): List<PinnedRevisionRef>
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
 * The gross of one capitalisation. A retried claim ([alreadyClaimed]) never consults the IR: it replays the
 * gross frozen with the claim (`claimed_gross_amount`, same pattern as the tax profile, #1355), so a mode change
 * or a refusal between the crashed attempt and the retry can neither change the amount nor stall the recovery.
 * A claim committed before V23 carries no frozen gross; it was decided by the legacy rounding (the IR could not
 * decide anything then), so it is re-derived with exactly that rounding. Only a fresh claim asks the IR, and
 * falls back to the legacy rounding where the IR does not govern.
 */
internal fun InterestIrDecisionPort?.claimGross(
    accountId: UUID,
    productId: String,
    ccy: CurrencyCode,
    periodTo: LocalDate,
    accruals: List<InterestAccrual>,
    alreadyClaimed: Boolean,
): Uni<BigDecimal> {
    val total = accruals.fold(BigDecimal.ZERO) { acc, a -> acc + a.accruedAmount }
    if (alreadyClaimed) {
        val gross = accruals.firstNotNullOfOrNull { it.claimedGrossAmount }
            ?: RoundingPolicy.LEDGER_POSTING.round(total, ccy)
        return Uni.createFrom().item(gross)
    }
    return (this ?: InterestIrDecisionPort.LEGACY)
        .capitalisationGross(accountId, productId, ccy.code, periodTo, total, accruals.map { it.configId }.toSet())
        .map { it ?: RoundingPolicy.LEDGER_POSTING.round(total, ccy) }
}

private const val ACCRUAL_SCALE = 6
