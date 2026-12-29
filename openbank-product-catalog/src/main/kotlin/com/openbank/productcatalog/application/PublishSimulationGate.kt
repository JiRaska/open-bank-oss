// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.RuleViolation
import com.openbank.libs.product.ir.Hook
import com.openbank.libs.product.ir.ProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.replay.BehaviourDiff
import com.openbank.libs.product.replay.DiffOptions
import com.openbank.libs.product.replay.ProductBehaviourDiff
import com.openbank.libs.product.replay.ReplayPortfolio
import com.openbank.libs.product.replay.ReplayRange
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * The publish gate's synthetic portfolio: a pure function of its arguments, sized by the gate and shaped
 * for the products [replayed] describe. A port, because the generator speaks movement vocabulary the
 * kernel does not carry (ADR-0257).
 */
fun interface SyntheticPortfolioSource {
    fun generate(
        seed: Long,
        size: Int,
        currency: String,
        range: ReplayRange,
        replayed: List<ProductRevisionIr>,
    ): ReplayPortfolio
}

/** What the checker states when the gate requires an acknowledgement (ADR-0352 §11.4). */
data class SimulationAcknowledgement(val actorId: String, val reason: String)

/**
 * The simulation verdict publish-ir binds to: the exact candidate hash, the baseline revision and hash
 * that were effective when it was computed, the server-side synthetic portfolio, and the outcome.
 * [kind] is one of [PublishSimulationGate.FIRST_PUBLISH], [PublishSimulationGate.NEW_CONTRACTS],
 * [PublishSimulationGate.REPRICE].
 */
data class PublishSimulationVerdict(
    val offeringId: UUID,
    val kind: String,
    val candidateHash: String,
    val baselineRevisionId: UUID?,
    val baselineHash: String?,
    val valid: Boolean,
    val identical: Boolean,
    val changedAccounts: Int,
    val thresholdCrossed: Int,
    val materialityThreshold: BigDecimal,
    val portfolioSeed: Long,
    val portfolioSize: Int,
    val rangeFrom: LocalDate,
    val rangeTo: LocalDate,
    val diffSha256: String,
    val acknowledgementRequired: Boolean,
) {
    /** Stable token for this exact review, including the canonical behaviour diff's SHA-256. */
    val reviewSha256: String
        get() = PublishSimulationGate.sha256Hex(
            listOf(
                "openbank.product-publish-review.v1",
                offeringId,
                kind,
                candidateHash,
                baselineRevisionId,
                baselineHash,
                valid,
                identical,
                changedAccounts,
                thresholdCrossed,
                materialityThreshold.stripTrailingZeros().toPlainString(),
                portfolioSeed,
                portfolioSize,
                rangeFrom,
                rangeTo,
                diffSha256,
                acknowledgementRequired,
            ).joinToString("|"),
        )
}

/** A verdict as recorded in the publishing transaction, with the acknowledgement when one was given. */
data class PublishSimulationEvidence(
    val id: UUID,
    val revisionId: UUID,
    val verdict: PublishSimulationVerdict,
    val acknowledgement: SimulationAcknowledgement?,
    val recordedAt: Instant,
)

/** The candidate's simulation is not valid (money not conserved): an interpreter defect, never publishable. */
class PublishSimulationInvalidException :
    RuleViolation(
        clientMessage = "the revision's publish simulation is not valid and cannot be published",
        errorCode = CatalogErrorCode.PRODUCT_SIMULATION_INVALID,
    )

/** Outcomes moved (or crossed materiality) and the request carries no acknowledgement. */
class PublishSimulationAcknowledgementRequiredException(kind: String) :
    RuleViolation(
        clientMessage = "simulation changed outcomes ($kind); submit acknowledgement and its preview digest",
        errorCode = CatalogErrorCode.PRODUCT_SIMULATION_ACKNOWLEDGEMENT_REQUIRED,
    )

/** The checked verdict changed since review or its baseline changed during publication. */
class PublishSimulationStaleException :
    Conflict(
        clientMessage = "the publish simulation changed; review it again before publishing",
        errorCode = CatalogErrorCode.PRODUCT_SIMULATION_STALE,
    )

/**
 * ADR-0352 §11.4 / phase 5 simulation gate. Before publish-ir signs a revision, the catalog replays a
 * deterministic, server-sized synthetic portfolio under the effective published revision (baseline)
 * and under the candidate, through the same pure interpreter production runs:
 *
 * - no IR baseline (FIRST_PUBLISH): the candidate must replay valid; nothing else is compared;
 * - NEW_CONTRACTS: an acknowledgement is required when outcomes differ or any account crosses materiality;
 * - REPRICE (the candidate declares an `onParameterChange` hook, i.e. it moves existing contracts):
 *   stricter, an acknowledgement is required whenever ANY account changes.
 *
 * The caller cannot choose or shrink the portfolio: its seed is derived from the offering and both
 * hashes, its size and range are fixed here. Read-only; the evidence is persisted by publish-ir.
 */
@ApplicationScoped
class PublishSimulationGate(
    private val clock: Clock,
    private val portfolios: SyntheticPortfolioSource,
    arithmetic: ProductArithmetic,
    private val permits: ReplayPermits,
) {
    private val diff = ProductBehaviourDiff(ProductInterpreter(arithmetic))

    /** The four facts the gate reads off a behavioural diff, plus its canonical bytes. */
    data class Outcome(
        val valid: Boolean,
        val identical: Boolean,
        val changedAccounts: Int,
        val thresholdCrossed: Int,
        val canonicalJson: String,
    )

    /** The diff itself. A seam for tests that must force an invalid run; production never replaces it. */
    fun interface Engine {
        fun run(a: ProductRevisionIr, b: ProductRevisionIr, portfolio: ReplayPortfolio, range: ReplayRange): Outcome
    }

    internal var engine: Engine =
        Engine { a, b, portfolio, range -> outcomeOf(diff.diff(a, b, portfolio, range, OPTIONS)) }

    fun evaluate(
        offeringId: UUID,
        candidate: ProductRevisionIr,
        baselineRevisionId: UUID?,
        baseline: ProductRevisionIr?,
        currency: String,
    ): PublishSimulationVerdict {
        val seed = seedOf(offeringId, candidate.revisionHash, baseline?.revisionHash)
        val from = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        val range = ReplayRange(from, from.plusDays(RANGE_DAYS - 1), ZoneOffset.UTC)
        // One permit from the replica's shared replay pool (backtest, explain, this gate): a run is
        // ~1 GB of short-lived allocation, so the cap bounds GC and CPU pressure; beyond it, 429.
        val result = permits.withPermit {
            val portfolio = portfolios.generate(
                seed,
                PORTFOLIO_SIZE,
                currency,
                range,
                listOfNotNull(baseline, candidate),
            )
            engine.run(baseline ?: candidate, candidate, portfolio, range)
        }
        val changed = result.changedAccounts
        val crossed = result.thresholdCrossed
        val kind = when {
            baseline == null -> FIRST_PUBLISH
            candidate.hooks[Hook.ON_PARAMETER_CHANGE].orEmpty().isNotEmpty() -> REPRICE
            else -> NEW_CONTRACTS
        }
        val acknowledgementRequired = when (kind) {
            FIRST_PUBLISH -> false
            REPRICE -> !result.identical || changed > 0 || crossed > 0
            else -> !result.identical || crossed > 0
        }
        return PublishSimulationVerdict(
            offeringId = offeringId,
            kind = kind,
            candidateHash = candidate.revisionHash,
            baselineRevisionId = baselineRevisionId,
            baselineHash = baseline?.revisionHash,
            valid = result.valid,
            identical = result.identical,
            changedAccounts = changed,
            thresholdCrossed = crossed,
            materialityThreshold = OPTIONS.materialityThreshold,
            portfolioSeed = seed,
            portfolioSize = PORTFOLIO_SIZE,
            rangeFrom = range.from,
            rangeTo = range.to,
            diffSha256 = sha256Hex(result.canonicalJson),
            acknowledgementRequired = acknowledgementRequired,
        )
    }

    /** Refuses a verdict publish-ir must not proceed on; returns the acknowledgement to record, if any. */
    fun admit(
        verdict: PublishSimulationVerdict,
        acknowledgement: SimulationAcknowledgement?,
        expectedReviewSha256: String? = null,
    ): SimulationAcknowledgement? {
        if (!verdict.valid) throw PublishSimulationInvalidException()
        requireMatchingReview(verdict, expectedReviewSha256)
        if (verdict.acknowledgementRequired && (acknowledgement == null || expectedReviewSha256 == null)) {
            throw PublishSimulationAcknowledgementRequiredException(verdict.kind)
        }
        return acknowledgement
    }

    private fun requireMatchingReview(verdict: PublishSimulationVerdict, expectedReviewSha256: String?) {
        if (expectedReviewSha256 != null && expectedReviewSha256 != verdict.reviewSha256) {
            throw PublishSimulationStaleException()
        }
    }

    companion object {
        const val FIRST_PUBLISH: String = "FIRST_PUBLISH"
        const val NEW_CONTRACTS: String = "NEW_CONTRACTS"
        const val REPRICE: String = "REPRICE"

        /**
         * Server-side size and horizon: 250 holdings over a year, ~91k holding-days. Measured on #18794
         * (savings IR, one core): ~1.0 GB allocated and ~0.8-1.6 s per run, but only ~1-3 MB live after
         * any GC during it; the run holds no more than one portfolio's postings and two aggregate results.
         */
        const val PORTFOLIO_SIZE: Int = 250
        const val RANGE_DAYS: Long = 365
        val OPTIONS: DiffOptions = DiffOptions()

        private const val SEED_BYTES = 8

        fun outcomeOf(d: BehaviourDiff): Outcome = Outcome(
            valid = d.valid,
            identical = d.identical,
            changedAccounts = (d.tree["changedAccounts"] as Number).toInt(),
            thresholdCrossed = (d.tree["thresholdCrossed"] as List<*>).size,
            canonicalJson = d.canonicalJson,
        )

        fun seedOf(offeringId: UUID, candidateHash: String, baselineHash: String?): Long {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$offeringId|$candidateHash|${baselineHash ?: "-"}".toByteArray(Charsets.UTF_8))
            return ByteBuffer.wrap(digest, 0, SEED_BYTES).long
        }

        fun sha256Hex(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
