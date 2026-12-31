// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.productrevision.shadow

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Why a legacy decision could not be compared with the product IR (ADR-0352 §6). Each is its own
 * value of `openbank_product_shadow_not_comparable_total{reason}`, never folded into "compared":
 * a shadow that compared nothing must read as exactly that, not as agreement (ADR-0252 phase 0).
 */
enum class ShadowNotComparable {
    /** The pinned revision carries no product IR: the product has not been migrated. Expected today. */
    NO_IR,

    /** The signed copy could not be fetched (catalog down); the input stays queued and is retried. */
    REVISION_UNAVAILABLE,

    /** Signature verification is switched off for this consumer, so the IR is not trusted. */
    VERIFICATION_DISABLED,

    /** The copy failed verification (bad signature, hash mismatch, invalid IR): a defect to investigate. */
    VERIFICATION_FAILED,

    /** The verifier could not answer (OpenBao unreachable); retried, never a pass. */
    VERIFIER_UNAVAILABLE,

    /** A legacy decision has no counterpart rule in the IR (or the reverse): the mapping is incomplete. */
    RULE_UNMAPPED,

    /** A required comparison input was not captured; no economic decision can be compared. */
    INPUT_UNKNOWN,

    /**
     * The interpreter refused to evaluate (a run limit), or produced a `Post` that is not balanced per
     * currency. An interpreter defect, never a ledger error to discover later (ADR-0352 §8).
     */
    IR_EVALUATION_FAILED,

    /**
     * The revision reads a fact this consumer has no read port for. The `ir` decision mode would refuse
     * every such input, so in shadow this is the pre-switch signal that the switch is not yet safe.
     */
    IR_FACT_UNSUPPORTED,

    /**
     * The contract predates the IR pin, so which IR it was sold under is not known, and is not guessed.
     * Expected for every old contract; it is not [NO_IR], which is a recorded fact about the revision.
     */
    PIN_UNKNOWN,

    /** The legacy operation answers a question the IR has no rule for, so there is nothing to compare. */
    OUT_OF_SCOPE,

    /**
     * The revision carried an IR when the contract was originated, but without a complete signed identity, so
     * the contract can never be verified. A defect in the published revision, unlike [NO_IR] and [PIN_UNKNOWN].
     */
    PIN_INCOMPLETE,

    /** The comparator itself failed on the input (database, lost claims) until its attempts ran out. */
    PROCESSING_FAILED,
    ;

    val tag: String get() = name.lowercase()
}

/**
 * The shadow comparator's metrics, shared by every phase-3 consumer (billing, interest, lending,
 * account) so the alert rules read ONE family of series (ADR-0352 §6):
 *
 * - `openbank_product_shadow_inputs_total{consumer}` — legacy decisions queued for comparison;
 * - `openbank_product_shadow_compared_total{consumer,product,rule_id}` — decisions compared;
 * - `openbank_product_shadow_diverged_total{consumer,product,rule_id}` — of those, the ones where the
 *   IR decided differently (a subset of compared, never a separate population);
 * - `openbank_product_shadow_last_diverged_timestamp_seconds{consumer,product,rule_id}` — last divergence time;
 * - `openbank_product_shadow_not_comparable_total{consumer,reason}` — decisions that could not be
 *   compared, by [ShadowNotComparable];
 * - `openbank_product_shadow_retried_total{consumer,reason}` — attempts that ended in a retry, for a consumer
 *   that counts `not_comparable` only at an input's final outcome (lending). Never a decision of its own;
 * - `openbank_product_shadow_last_evidence_lost_timestamp_seconds{consumer,cause}` — last time an input was closed
 *   without a verdict (`*_exhausted`, `facts_expired`), or its outcome was not written by the claim that produced it.
 *
 * Cardinality is bounded by construction: `product` is a product code and `rule_id` an IR rule id
 * declared in a revision (at most a few dozen per product); no account, contract or amount is ever
 * a tag (threat model: the comparator must not become an information channel).
 *
 * A plain class, not a CDI bean (ADR-0320 rule 1): a consumer constructs one with its registry.
 * A `null` registry disables metrics and changes nothing else.
 */
class ProductShadowRecorder(private val registry: MeterRegistry?, private val consumer: String) {

    private val lastDivergence = ConcurrentHashMap<Pair<String, String>, AtomicLong>()
    private val lastLoss = ConcurrentHashMap<String, AtomicLong>()

    init {
        require(CONSUMER.matches(consumer)) { "consumer must be a lower-case service short name" }
    }

    fun inputQueued() {
        counter(INPUTS, INPUTS_HELP)?.increment()
    }

    /** One legacy decision compared with the IR rule [ruleId] of product [productCode]. */
    fun compared(productCode: String, ruleId: String, diverged: Boolean) {
        val reg = registry ?: return
        Counter.builder(COMPARED).tag(TAG_CONSUMER, consumer).tag(TAG_PRODUCT, productCode).tag(TAG_RULE, ruleId)
            .description("Legacy decisions compared with the product IR (ADR-0352)").register(reg).increment()
        if (diverged) {
            Counter.builder(DIVERGED).tag(TAG_CONSUMER, consumer).tag(TAG_PRODUCT, productCode).tag(TAG_RULE, ruleId)
                .description("Compared decisions where the product IR decided differently (ADR-0352)")
                .register(reg).increment()
            val now = reg.config().clock().wallTime()
            // Prometheus can first scrape the counter after it has already incremented.
            lastDivergence.computeIfAbsent(productCode to ruleId) {
                val timestamp = AtomicLong(now)
                Gauge.builder(LAST_DIVERGED_TIMESTAMP_SECONDS, timestamp) { it.get() / MILLIS_PER_SECOND }
                    .tag(TAG_CONSUMER, consumer).tag(TAG_PRODUCT, productCode).tag(TAG_RULE, ruleId)
                    .description("Unix time of the latest Product IR divergence (ADR-0352)")
                    .register(reg)
                timestamp
            }.accumulateAndGet(now, ::maxOf)
        }
    }

    fun notComparable(reason: ShadowNotComparable) {
        counter(NOT_COMPARABLE, NOT_COMPARABLE_HELP, reason.tag)?.increment()
    }

    /** One attempt that will be made again; [reason] is a fixed label, never free text. */
    fun retried(reason: String) {
        counter(RETRIED, RETRIED_HELP, reason.lowercase())?.increment()
    }

    /**
     * Records that evidence was lost now. [cause] is a fixed label: an outcome ending `_EXHAUSTED`,
     * `FACTS_EXPIRED`, [CAUSE_PERSIST_FAILED] or [CAUSE_LOST_LEASE]. A time and not a count, because Prometheus sees no increase
     * in a counter it first scrapes at one.
     */
    fun evidenceLost(cause: String) {
        val reg = registry ?: return
        lossTime(cause).accumulateAndGet(reg.config().clock().wallTime(), ::maxOf)
    }

    /**
     * Registers the inputs series and the series for [reasons] at zero, so a reason an alert reads is present
     * before its first occurrence: an absent series and a zero one are different answers (ADR-0252 phase 0).
     */
    fun registerEagerly(vararg reasons: ShadowNotComparable) {
        counter(INPUTS, INPUTS_HELP)
        reasons.forEach { counter(NOT_COMPARABLE, NOT_COMPARABLE_HELP, it.tag) }
    }

    /** Registers [retried] at zero for [reasons]; only for a consumer that calls it. */
    fun registerRetried(reasons: Iterable<String>) {
        reasons.forEach { counter(RETRIED, RETRIED_HELP, it.lowercase()) }
    }

    /** Registers [evidenceLost] at zero ("never") for every cause in [causes] the consumer can report. */
    fun registerLosses(causes: Iterable<String>) {
        causes.forEach { lossTime(it) }
    }

    private fun lossTime(cause: String): AtomicLong = lastLoss.computeIfAbsent(cause.lowercase()) { tag ->
        val timestamp = AtomicLong(0)
        registry?.let { reg ->
            Gauge.builder(LAST_EVIDENCE_LOST_TIMESTAMP_SECONDS, timestamp) { it.get() / MILLIS_PER_SECOND }
                .tag(TAG_CONSUMER, consumer).tag("cause", tag)
                .description("Unix time shadow evidence was last lost, by cause; 0 = never (ADR-0352)")
                .register(reg)
        }
        timestamp
    }

    private fun counter(name: String, help: String, reason: String? = null): Counter? {
        val reg = registry ?: return null
        val builder = Counter.builder(name).tag(TAG_CONSUMER, consumer).description(help)
        return (if (reason == null) builder else builder.tag("reason", reason)).register(reg)
    }

    companion object {
        const val INPUTS = "openbank_product_shadow_inputs_total"
        const val COMPARED = "openbank_product_shadow_compared_total"
        const val DIVERGED = "openbank_product_shadow_diverged_total"
        private const val LAST_DIVERGED_TIMESTAMP_SECONDS = "openbank_product_shadow_last_diverged_timestamp_seconds"
        const val NOT_COMPARABLE = "openbank_product_shadow_not_comparable_total"
        const val RETRIED = "openbank_product_shadow_retried_total"
        private const val LAST_EVIDENCE_LOST_TIMESTAMP_SECONDS =
            "openbank_product_shadow_last_evidence_lost_timestamp_seconds"

        /** [evidenceLost]: a row whose outcome could not be written; its lease offers it again. */
        const val CAUSE_PERSIST_FAILED = "persist_failed"

        /** [evidenceLost]: a claim another worker took over, so this one's work was thrown away. */
        const val CAUSE_LOST_LEASE = "lost_lease"
        private const val INPUTS_HELP = "Legacy decisions queued for comparison with the product IR (ADR-0352)"
        private const val NOT_COMPARABLE_HELP =
            "Legacy decisions the shadow could not compare, by reason (ADR-0352)"
        private const val RETRIED_HELP =
            "Shadow comparison attempts that ended in a retry, by reason (ADR-0352)"
        private const val MILLIS_PER_SECOND = 1000.0
        private const val TAG_CONSUMER = "consumer"
        private const val TAG_PRODUCT = "product"
        private const val TAG_RULE = "rule_id"
        private val CONSUMER = Regex("^[a-z][a-z0-9-]{1,40}$")
    }
}
