// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.out.InterestIrDecisionPort
import com.openbank.interest.application.port.out.PinnedRevisionRef
import com.openbank.interest.application.port.out.PinnedRevisionRefPort
import com.openbank.interest.application.port.out.ProductIrDecisionRefusedException
import com.openbank.interest.application.port.out.RevisionUse
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.ir.RateType
import com.openbank.libs.productrevision.shadow.ShadowNotComparable
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.Uni
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * Interest's IR decision path (`decision-mode: ir`, ADR-0352 §9 phase 3 switch, §10).
 *
 * Two halves, because the decision runs inside the reactive accrual and capitalisation transactions,
 * where neither a catalog fetch nor a blocking signature verification belongs:
 *
 * - [preload] (driven off the posting path by its own scheduler tick, which also fires at boot) resolves
 *   every pinned revision, and every one a first accrual can pin to, through [VerifiedRevisionResolver], keyed by revision id and checked against the
 *   pin's content hash, then PREFLIGHTS it: one probe accrual and one probe capitalisation through
 *   [InterestIrDecider]. A revision the IR cannot decide structurally (a loyalty bonus, a multi-band tier,
 *   a missing accrue rule, a missing capitalise rule on a revision that can accrue anything, a rule shape or
 *   rounding the legacy path has no counterpart for, a rate or day count that is not the pinned config's, a
 *   currency mismatch, an evaluation error) is recorded as not
 *   eligible for `ir` and counted once as `openbank_interest_product_ir_preload_refusals_total{reason}`
 *   with the specific construct in the reason. Each revision is isolated: one that throws is counted
 *   (`PRELOAD_ERROR`) and the others still load.
 * - [accrualAmount] / [capitalisationGross] read the account's pin and the preloaded IR only, and decide
 *   through [InterestIrDecider]. An ineligible revision refuses deterministically (never legacy, never
 *   posted; the daily run counts it apart as `IR_REFUSED` and the ledger holds the day). A pinned revision that is
 *   not preloaded (yet, or because verification failed) refuses with `PRODUCT_IR_NOT_PRELOADED`, transient.
 *
 * Product identity: interest holds no productId-to-productCode mapping, so the guard is the pin's own
 * record. The pinned revision's rate config must have been cached for the product being decided, and a
 * product code must never be pinned under two interest products; either breach refuses with
 * `PRODUCT_IR_IDENTITY_MISMATCH` (transient: it is an integrity alarm that holds the day until resolved).
 *
 * What the IR does not govern stays legacy by design (ADR-0341): an accrual whose rate config is not
 * the pinned revision's (an operator override), a capitalisation whose set contains any such accrual,
 * and an unpinned account answer null.
 */
class InterestIrDecisionService(
    private val pins: PinnedRevisionRefPort,
    private val resolver: VerifiedRevisionResolver,
    private val decider: InterestIrDecider,
    private val clock: Clock,
    private val meters: MeterRegistry? = null,
) : InterestIrDecisionPort {

    private data class Entry(val contentHash: String, val revision: ProductRevisionIr)

    private data class Ineligible(val contentHash: String, val reason: String, val use: RevisionUse)

    private val verified = ConcurrentHashMap<UUID, Entry>()
    private val ineligible = ConcurrentHashMap<UUID, Ineligible>()
    private val productsByCode = ConcurrentHashMap<String, MutableSet<String>>()
    private val lastPreload = AtomicLong(0)
    private val log = Logger.getLogger(InterestIrDecisionService::class.java)

    init {
        // Registered at construction, so "has not run yet" reads 0 and not an absent series (#21147).
        meters?.let { reg ->
            Gauge.builder(PRELOAD_COMPLETED_AT, lastPreload) { it.get().toDouble() }.register(reg)
            Gauge.builder(PRELOAD_INELIGIBLE, ineligible) { held ->
                held.values.count { it.use != RevisionUse.ENDED }.toDouble()
            }.register(reg)
        }
    }

    /**
     * Resolves and preflights every revision not yet settled: the pinned ones, and those a first accrual can pin to.
     * The latter cannot wait for their pin: it is written in the accrual transaction, which a refusal rolls back,
     * so the revision would never be seen here (#21164). Returns how many are eligible afterwards.
     */
    @Suppress("TooGenericExceptionCaught") // per-revision isolation: any failure of one is counted, never fatal
    suspend fun preload(probeDate: LocalDate = LocalDate.now(ZoneOffset.UTC), limit: Int = DEFAULT_PRELOAD_LIMIT): Int {
        val pinned = pins.pinnedRevisions(limit)
        val firstUse = pins.firstUseRevisions(limit, probeDate)
        val refs = (pinned + firstUse).distinctBy { it.revisionId }
        for (ref in refs) {
            try {
                preloadOne(ref, probeDate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // One revision must not stop the others: counted, retried next tick.
                log.warnf(e, "product IR preload of revision %s failed", ref.revisionId)
                if (ref.use != RevisionUse.ENDED) count(PRELOAD_REFUSED, "reason", PRELOAD_ERROR)
            }
        }
        for (ref in refs) ineligible.computeIfPresent(ref.revisionId) { _, held -> held.copy(use = ref.use) }
        pinned.forEach(bindProductCode)
        // A revision no account is pinned to or can be pinned to any more is nobody's problem: its verdict must not hold the gauge up.
        // A full page may be cut off, so it proves neither that nor that every revision is settled.
        val complete = pinned.size < limit && firstUse.size < limit
        if (complete) ineligible.keys.retainAll(refs.map { it.revisionId }.toSet())
        if (complete &&
            refs.all { it.use == RevisionUse.ENDED || settled(it) }
        ) {
            lastPreload.set(clock.instant().epochSecond)
        }
        return verified.size
    }

    /** The reason [revisionId] is not eligible for `ir`, or null; for operators and tests. */
    fun ineligibleReason(revisionId: UUID): String? = ineligible[revisionId]?.reason

    private val settled = { ref: PinnedRevisionRef ->
        verified[ref.revisionId]?.contentHash == ref.contentHash ||
            ineligible[ref.revisionId]?.contentHash == ref.contentHash
    }

    /** Only a pin binds a product code: an unused revision must not make another product's accounts refuse. */
    private val bindProductCode = { ref: PinnedRevisionRef ->
        val code = verified[ref.revisionId]?.revision?.productCode
        if (code != null && ref.productId != null) productsByCode.computeIfAbsent(code) { newSet() }.add(ref.productId)
    }

    private val hold = { ref: PinnedRevisionRef, refusal: String ->
        ineligible[ref.revisionId] = Ineligible(ref.contentHash, refusal, ref.use)
        // An ended revision decides nothing unless an old date is re-run, and that refusal is counted then.
        if (ref.use != RevisionUse.ENDED) {
            log.errorf(
                "product IR: revision %s is NOT eligible for decision-mode ir (%s); accounts pinned to it are " +
                    "refused, counted and not posted",
                ref.revisionId,
                refusal,
            )
            count(PRELOAD_REFUSED, "reason", refusal)
        }
    }

    private suspend fun preloadOne(ref: PinnedRevisionRef, probeDate: LocalDate) {
        if (settled(ref)) return
        when (val r = resolver.resolve(ref.revisionId.toString(), ref.contentHash)) {
            is VerifiedRevisionResolver.Resolution.Loaded -> {
                val refusal = preflight(ref, r.revision, probeDate)
                if (refusal == null) {
                    verified.putIfAbsent(ref.revisionId, Entry(ref.contentHash, r.revision))
                } else {
                    hold(ref, refusal)
                }
            }
            is VerifiedRevisionResolver.Resolution.Refused -> when {
                // Final: a published revision is immutable, so one without an IR never gets one.
                r.reason == ShadowNotComparable.NO_IR -> hold(ref, NO_IR)
                ref.use != RevisionUse.ENDED -> count(PRELOAD_REFUSED, "reason", r.label)
            }
        }
    }

    /** A probe accrual and capitalisation: the deterministic refusal reason, or null when the IR decides both. */
    private fun preflight(ref: PinnedRevisionRef, revision: ProductRevisionIr, on: LocalDate): String? = try {
        val currency = ref.currency ?: revision.currency
        val productId = ref.productId ?: revision.productCode
        val id = ref.revisionId.toString()
        decider.accrual(revision, id, AccrualRequest(PROBE_ACCOUNT, productId, PROBE_BALANCE, currency, on))
        decider.capitalisation(revision, id, PROBE_ACCOUNT, productId, currency, on, probeAccrued(revision))
        // Without a config the pin governs nothing (see accrualAmount), so there are no terms to hold it to.
        if (ref.configId != null) decider.requireSameTerms(revision, ref.annualRate, ref.dayCount)
        null
    } catch (e: ProductIrDecisionRefusedException) {
        e.reason
    }

    override fun accrualAmount(request: AccrualRequest, configId: UUID): Uni<BigDecimal?> =
        pins.find(request.accountId, request.productId, request.currency).map { ref ->
            // Not the revision's decision: an operator override wins over a pin (ADR-0341), and an unpinned
            // account accrues on an operator-managed rate.
            if (ref == null || ref.configId != configId) {
                null
            } else {
                decided("accrual") {
                    decider.accrual(revisionFor(ref, request.productId), ref.revisionId.toString(), request)
                }
            }
        }

    override fun capitalisationGross(
        accountId: UUID,
        productId: String,
        currency: String,
        periodTo: LocalDate,
        totalAccrued: BigDecimal,
        configIds: Set<UUID>,
    ): Uni<BigDecimal?> = pins.find(accountId, productId, currency).map { ref ->
        // Only a set accrued entirely under the pinned revision's config is the revision's to capitalise; a set
        // holding any operator-override accrual stays legacy, like the override accruals themselves.
        if (ref == null || ref.configId == null || configIds != setOf(ref.configId)) {
            null
        } else {
            decided("capitalisation") {
                decider.capitalisation(
                    revisionFor(ref, productId),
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

    private fun revisionFor(ref: PinnedRevisionRef, productId: String): ProductRevisionIr {
        val entry = verified[ref.revisionId]?.takeIf { it.contentHash == ref.contentHash }
        val denied = ineligible[ref.revisionId]?.takeIf { it.contentHash == ref.contentHash }
        val refusal = when {
            denied != null -> ProductIrDecisionRefusedException(denied.reason, deterministic = true)
            entry == null -> ProductIrDecisionRefusedException(NOT_PRELOADED)
            !identityHolds(ref, entry.revision, productId) -> ProductIrDecisionRefusedException(IDENTITY_MISMATCH)
            else -> null
        }
        // `refusal == null` implies a held entry.
        val revision = entry?.takeIf { refusal == null }?.revision
            ?: throw (refusal ?: ProductIrDecisionRefusedException(NOT_PRELOADED))
        // Again at the decision: the config is a row of its own, and the preflight is not repeated once settled.
        decider.requireSameTerms(revision, ref.annualRate, ref.dayCount)
        return revision
    }

    /** The pin's config was cached for [productId], and the revision's product code is bound to no other product. */
    private fun identityHolds(ref: PinnedRevisionRef, revision: ProductRevisionIr, productId: String): Boolean =
        (ref.productId == null || ref.productId == productId) &&
            productsByCode[revision.productCode].orEmpty().all { it == productId }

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
        const val NO_IR = "PRODUCT_IR_NO_IR"
        const val IDENTITY_MISMATCH = "PRODUCT_IR_IDENTITY_MISMATCH"
        const val PRELOAD_ERROR = "PRELOAD_ERROR"
        const val DECIDED = "openbank_interest_product_ir_decisions_total"
        const val REFUSED = "openbank_interest_product_ir_refusals_total"
        const val PRELOAD_REFUSED = "openbank_interest_product_ir_preload_refusals_total"

        /** Epoch seconds of the last preload that left every pinned or open revision either verified or not
         * eligible; 0 before. */
        const val PRELOAD_COMPLETED_AT = "openbank_interest_product_ir_preload_completed_timestamp_seconds"

        /** Pinned or open revisions currently held as not eligible for `ir`. Meaningful once a preload has completed. */
        const val PRELOAD_INELIGIBLE = "openbank_interest_product_ir_preload_ineligible_revisions"
        const val DEFAULT_PRELOAD_LIMIT = 10_000
        private val PROBE_ACCOUNT: UUID = UUID(0, 0)
        private val PROBE_BALANCE = BigDecimal("1000.00")
        private val PROBE_ACCRUED = BigDecimal("1.000000")

        /**
         * What a period can accrue under [revision]: a zero-rate revision only ever zero, so it needs no capitalise
         * rule (#21046). Read from the signed rate and not from the probe accrual, which also rounds a tiny rate to zero.
         */
        private fun probeAccrued(revision: ProductRevisionIr): BigDecimal {
            val terms = revision.interest
            val zeroRate = terms?.rateType == RateType.FIXED && terms.rate?.signum() == 0
            return if (zeroRate) BigDecimal.ZERO else PROBE_ACCRUED
        }

        private fun newSet(): MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
