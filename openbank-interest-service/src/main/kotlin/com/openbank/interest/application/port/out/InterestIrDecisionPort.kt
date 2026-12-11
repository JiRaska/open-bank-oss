// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.port.out

import com.openbank.interest.domain.model.AccrualRequest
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

    /** The gross capitalised amount (currency scale) of a claimed set whose raw accruals sum to [totalAccrued]. */
    fun capitalisationGross(
        accountId: UUID,
        productId: String,
        currency: String,
        periodTo: LocalDate,
        totalAccrued: BigDecimal,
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
            ): Uni<BigDecimal?> = Uni.createFrom().nullItem()
        }
    }
}

/** The IR governs this amount and could not decide it; [reason] is `PRODUCT_IR_<cause>`. Fail-closed, counted. */
class ProductIrDecisionRefusedException(val reason: String, cause: Throwable? = null) :
    RuntimeException("product IR refused the decision: $reason", cause)

/** The ADR-0341 pin of one (account, product, currency): the revision, its catalog content hash and its config. */
data class PinnedRevisionRef(val revisionId: UUID, val contentHash: String, val configId: UUID?)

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

/** The IR's capitalised gross where it governs, else the legacy ledger-posting rounding of [total]. */
internal fun InterestIrDecisionPort?.grossOr(
    accountId: UUID,
    productId: String,
    ccy: CurrencyCode,
    periodTo: LocalDate,
    total: BigDecimal,
): Uni<BigDecimal> = (this ?: InterestIrDecisionPort.LEGACY)
    .capitalisationGross(accountId, productId, ccy.code, periodTo, total)
    .map { it ?: RoundingPolicy.LEDGER_POSTING.round(total, ccy) }

private const val ACCRUAL_SCALE = 6
