// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.domain.mcp

import com.openbank.libs.fincrime.FraudVerdict
import java.math.BigDecimal

/**
 * ADR-0384 D5 / ADR-0139: the customer-MCP-channel risk signals fraud-service reads when a
 * customer approves a payment that started as an MCP client's proposal. SHADOW ONLY: the verdict
 * computed from these is recorded, measured and returned to the caller as evidence, and no
 * surface honours it (owner decision on #16605 section 5).
 *
 * Every field is a typed, data-minimised signal. There is no payee identifier here: the payee is
 * reduced to [newPayee] by fraud-service itself (keyed payee history, ADR-0377 D3) before this
 * value exists, so the rules never see an IBAN.
 */
data class McpProposalSignals(
    val amount: BigDecimal,
    val currency: String,
    /** Null when the payee could not be keyed (no counterparty, or no HMAC key provisioned). */
    val newPayee: Boolean?,
    /** Seconds between the MCP client connection (grant creation) and the proposal. */
    val connectionAgeAtProposalSeconds: Long,
    /** Seconds between the proposal and the customer's approval. */
    val proposalAgeSeconds: Long,
    /** True when this key thumbprint had never held an MCP grant for this party before. */
    val keyNovel: Boolean,
    /** Assessments of this party's proposals (this one excluded) in the trailing 24h. */
    val partyProposalsLast24h: Long,
    /** Of those, how many went to a payee the account had never paid. */
    val partyNewPayeeProposalsLast24h: Long,
) {
    init {
        require(amount.signum() > 0) { "amount must be positive" }
        require(connectionAgeAtProposalSeconds >= 0) { "connection age must not be negative" }
        require(proposalAgeSeconds >= 0) { "proposal age must not be negative" }
        require(partyProposalsLast24h >= 0 && partyNewPayeeProposalsLast24h >= 0) { "counts must not be negative" }
    }
}

// Rule weights of mcp-channel-rules-v1 (a change bumps MODEL_VERSION).
private const val W_NEW_PAYEE = 25
private const val W_AMOUNT_BAND_HIGH = 20
private const val W_YOUNG_CONNECTION = 20
private const val W_NOVEL_KEY = 10
private const val W_HASTY_APPROVAL = 10
private const val W_PROPOSAL_BURST = 15
private const val W_NEW_PAYEE_BURST = 30
private const val W_PAYEE_UNKNOWN = 0

/**
 * Bounded, explainable reason codes. A closed set: the metric label is this enum's name, so
 * cardinality is fixed at compile time, and each value maps to exactly one rule below.
 */
enum class McpRiskReason(val weight: Int) {
    /** Payee never paid from this account. */
    NEW_PAYEE(W_NEW_PAYEE),

    /** Amount at or above [McpProposalShadowRules.HIGH_AMOUNT]. */
    AMOUNT_BAND_HIGH(W_AMOUNT_BAND_HIGH),

    /** Proposal created within [McpProposalShadowRules.YOUNG_CONNECTION_SECONDS] of the connection. */
    YOUNG_CONNECTION(W_YOUNG_CONNECTION),

    /** A key thumbprint this party's MCP grants had never used. */
    NOVEL_KEY(W_NOVEL_KEY),

    /** Approved within [McpProposalShadowRules.HASTY_APPROVAL_SECONDS] of the proposal. */
    HASTY_APPROVAL(W_HASTY_APPROVAL),

    /** [McpProposalShadowRules.BURST_THRESHOLD] or more proposals by this party in 24h. */
    PROPOSAL_BURST(W_PROPOSAL_BURST),

    /** [McpProposalShadowRules.NEW_PAYEE_BURST_THRESHOLD] or more new-payee proposals in 24h. */
    NEW_PAYEE_BURST(W_NEW_PAYEE_BURST),

    /** The payee could not be keyed, so the new-payee rule did not see it. Weight 0: evidence only. */
    PAYEE_UNKNOWN(W_PAYEE_UNKNOWN),
}

/** Amount bands: bounded, never the amount itself, for metrics and the panel. */
enum class AmountBand { LOW, MEDIUM, HIGH }

/** One shadow decision. [verdict] is never [FraudVerdict.UNKNOWN]: the engine always decides. */
data class McpShadowAssessment(
    val verdict: FraudVerdict,
    val score: Int,
    val reasons: Set<McpRiskReason>,
    val amountBand: AmountBand,
    val modelVersion: String,
)

/**
 * Pure rule set, version [MODEL_VERSION]. Additive weights, capped at 100, mapped to the existing
 * verdicts (ADR-0384 D5: "Verdicts are the existing ones"). An MCP origin never LOWERS a score.
 *
 * The thresholds are a first calibration, not a measured baseline: that is the point of shadow
 * (docs/mcp-channel-shadow.en.md, "Drift and baseline"). Changing a weight or threshold bumps
 * [MODEL_VERSION] so every persisted decision names the rules that produced it.
 */
object McpProposalShadowRules {
    const val MODEL_VERSION = "mcp-channel-rules-v1"

    val HIGH_AMOUNT: BigDecimal = BigDecimal("5000")
    val MEDIUM_AMOUNT: BigDecimal = BigDecimal("500")
    const val YOUNG_CONNECTION_SECONDS = 3_600L
    const val HASTY_APPROVAL_SECONDS = 10L
    const val BURST_THRESHOLD = 5L
    const val NEW_PAYEE_BURST_THRESHOLD = 3L

    const val CHALLENGE_AT = 40
    const val REVIEW_AT = 60
    const val DECLINE_AT = 85
    private const val MAX_SCORE = 100

    fun assess(signals: McpProposalSignals): McpShadowAssessment {
        val band = bandOf(signals.amount)
        val reasons = buildSet {
            when (signals.newPayee) {
                true -> add(McpRiskReason.NEW_PAYEE)
                null -> add(McpRiskReason.PAYEE_UNKNOWN)
                false -> Unit
            }
            if (band == AmountBand.HIGH) add(McpRiskReason.AMOUNT_BAND_HIGH)
            if (signals.connectionAgeAtProposalSeconds < YOUNG_CONNECTION_SECONDS) add(McpRiskReason.YOUNG_CONNECTION)
            if (signals.keyNovel) add(McpRiskReason.NOVEL_KEY)
            if (signals.proposalAgeSeconds < HASTY_APPROVAL_SECONDS) add(McpRiskReason.HASTY_APPROVAL)
            if (signals.partyProposalsLast24h + 1 >= BURST_THRESHOLD) add(McpRiskReason.PROPOSAL_BURST)
            val newPayeeCount = signals.partyNewPayeeProposalsLast24h + if (signals.newPayee == true) 1 else 0
            if (newPayeeCount >= NEW_PAYEE_BURST_THRESHOLD) add(McpRiskReason.NEW_PAYEE_BURST)
        }
        val score = reasons.sumOf { it.weight }.coerceAtMost(MAX_SCORE)
        return McpShadowAssessment(verdictFor(score), score, reasons, band, MODEL_VERSION)
    }

    fun verdictFor(score: Int): FraudVerdict = when {
        score >= DECLINE_AT -> FraudVerdict.DECLINE
        score >= REVIEW_AT -> FraudVerdict.REVIEW
        score >= CHALLENGE_AT -> FraudVerdict.CHALLENGE
        else -> FraudVerdict.ALLOW
    }

    fun bandOf(amount: BigDecimal): AmountBand = when {
        amount >= HIGH_AMOUNT -> AmountBand.HIGH
        amount >= MEDIUM_AMOUNT -> AmountBand.MEDIUM
        else -> AmountBand.LOW
    }
}
