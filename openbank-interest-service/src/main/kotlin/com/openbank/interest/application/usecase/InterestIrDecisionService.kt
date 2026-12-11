// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.InterestIrDecisionPort
import com.openbank.interest.application.port.out.PinnedRevisionRef
import com.openbank.interest.application.port.out.PinnedRevisionRefPort
import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.libs.product.ir.ProductRevisionIr
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.Uni
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Interest's IR decision path (`decision-mode: ir`, ADR-0352 §9 phase 3 switch, §10).
 *
 * Two halves, because the decision runs inside the reactive accrual and capitalisation transactions,
 * where neither a catalog fetch nor a blocking signature verification belongs:
 *
 * - [preload] (driven off the posting path by the product-IR scheduler) resolves every pinned revision
 *   through [VerifiedRevisionResolver] and keeps the verified IR in memory, keyed by revision id and
 *   checked against the pin's content hash. A revision's identity names one canonical document, so an
 *   entry never goes stale.
 * - [accrualAmount] / [capitalisationGross] read the account's pin and the preloaded IR only, and decide
 *   through [InterestIrDecider]. A pinned revision that is not preloaded (yet, or because it failed
 *   verification) refuses with `PRODUCT_IR_NOT_PRELOADED`: fail-closed, counted, never legacy.
 *
 * What the IR does not govern stays legacy by design (ADR-0341): an accrual whose rate config is not
 * the pinned revision's (an operator override) and an unpinned account answer null.
 */
class InterestIrDecisionService(
    private val pins: PinnedRevisionRefPort,
    private val resolver: VerifiedRevisionResolver,
    private val decider: InterestIrDecider,
    private val meters: MeterRegistry? = null,
) : InterestIrDecisionPort {

    private data class Entry(val contentHash: String, val revision: ProductRevisionIr)

    private val verified = ConcurrentHashMap<UUID, Entry>()

    /** Resolves every pinned revision not yet held; returns how many are held afterwards. */
    suspend fun preload(limit: Int = DEFAULT_PRELOAD_LIMIT): Int {
        for (ref in pins.pinnedRevisions(limit)) {
            if (verified[ref.revisionId]?.contentHash == ref.contentHash) continue
            when (val r = resolver.resolve(ref.revisionId.toString(), ref.contentHash)) {
                is VerifiedRevisionResolver.Resolution.Loaded ->
                    verified.putIfAbsent(ref.revisionId, Entry(ref.contentHash, r.revision))
                is VerifiedRevisionResolver.Resolution.Refused -> count(PRELOAD_REFUSED, "reason", r.label)
            }
        }
        return verified.size
    }

    override fun accrualAmount(request: AccrualRequest, configId: UUID): Uni<BigDecimal?> =
        pins.find(request.accountId, request.productId, request.currency).map { ref ->
            // Not the revision's decision: an operator override wins over a pin (ADR-0341), and an unpinned
            // account accrues on an operator-managed rate.
            if (ref == null || ref.configId != configId) {
                null
            } else {
                decided("accrual") { decider.accrual(revisionFor(ref), ref.revisionId.toString(), request) }
            }
        }

    override fun capitalisationGross(
        accountId: UUID,
        productId: String,
        currency: String,
        periodTo: LocalDate,
        totalAccrued: BigDecimal,
    ): Uni<BigDecimal?> = pins.find(accountId, productId, currency).map { ref ->
        if (ref == null) {
            null
        } else {
            decided("capitalisation") {
                decider.capitalisation(
                    revisionFor(ref),
                    ref.revisionId.toString(),
                    accountId,
                    productId,
                    currency,
                    periodTo,
                    totalAccrued,
                )
            }
        }
    }

    private fun revisionFor(ref: PinnedRevisionRef): ProductRevisionIr {
        val entry = verified[ref.revisionId]
        if (entry == null || entry.contentHash != ref.contentHash) {
            throw ProductIrDecisionRefusedException(NOT_PRELOADED)
        }
        return entry.revision
    }

    private fun decided(kind: String, decide: () -> BigDecimal): BigDecimal = try {
        decide().also { count(DECIDED, "kind", kind) }
    } catch (e: ProductIrDecisionRefusedException) {
        count(REFUSED, "reason", e.reason)
        throw e
    }

    private fun count(name: String, tag: String, value: String) {
        val reg = meters ?: return
        Counter.builder(name).tag(tag, value).register(reg).increment()
    }

    companion object {
        const val NOT_PRELOADED = "PRODUCT_IR_NOT_PRELOADED"
        const val DECIDED = "openbank_interest_product_ir_decisions_total"
        const val REFUSED = "openbank_interest_product_ir_refusals_total"
        const val PRELOAD_REFUSED = "openbank_interest_product_ir_preload_refusals_total"
        const val DEFAULT_PRELOAD_LIMIT = 10_000
    }
}
