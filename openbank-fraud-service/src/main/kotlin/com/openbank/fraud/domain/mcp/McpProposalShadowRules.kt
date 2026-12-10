// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.domain.mcp

import com.openbank.fraud.domain.rules.FraudThresholdSet
import com.openbank.libs.fincrime.FraudVerdict
import java.math.BigDecimal

private const val NEW_PAYEE_WEIGHT = 25
private const val AMOUNT_BAND_HIGH_WEIGHT = 20
private const val HASTY_APPROVAL_WEIGHT = 10
private const val PROPOSAL_BURST_WEIGHT = 15
private const val NEW_PAYEE_BURST_WEIGHT = 30
private const val PAYEE_UNKNOWN_WEIGHT = 0
private const val MAX_SCORE = 100
private const val CHALLENGE_SCORE = 40
private const val REVIEW_SCORE = 60
private const val DECLINE_SCORE = 85
private const val HASTY_AGE_SECONDS = 10L
private const val PROPOSAL_BURST_PRIOR_COUNT = 4L
private const val NEW_PAYEE_BURST_PRIOR_COUNT = 2L

/** Server-derived inputs to the independent, non-enforcing MCP channel observation. */
data class McpProposalSignals(
    val amount: BigDecimal,
    val currency: String,
    val newPayee: Boolean?,
    val proposalAgeSeconds: Long,
    val previousProposals: Long,
    val previousNewPayees: Long,
)

/** Bounded, published reason vocabulary; no model or payee text reaches the audit record. */
enum class McpRiskReason(val weight: Int) {
    NEW_PAYEE(NEW_PAYEE_WEIGHT),
    AMOUNT_BAND_HIGH(AMOUNT_BAND_HIGH_WEIGHT),
    HASTY_APPROVAL(HASTY_APPROVAL_WEIGHT),
    PROPOSAL_BURST(PROPOSAL_BURST_WEIGHT),
    NEW_PAYEE_BURST(NEW_PAYEE_BURST_WEIGHT),
    PAYEE_UNKNOWN(PAYEE_UNKNOWN_WEIGHT),
}

data class McpShadowAssessment(
    val verdict: FraudVerdict,
    val score: Int,
    val reasons: Set<McpRiskReason>,
    val modelVersion: String,
)

/** Deterministic channel rules. Their result is evidence only, never an approval or lifecycle gate. */
object McpProposalShadowRules {
    const val MODEL_VERSION = "mcp-channel-rules-v1"

    fun assess(signals: McpProposalSignals, thresholds: FraudThresholdSet): McpShadowAssessment {
        val reasons = linkedSetOf<McpRiskReason>()
        if (signals.newPayee == true) reasons += McpRiskReason.NEW_PAYEE
        val amountThreshold = thresholds.thresholdFor(FraudThresholdSet.LARGE_SINGLE_TRANSACTION, signals.currency)
        if (amountThreshold != null && signals.amount >= amountThreshold) {
            reasons += McpRiskReason.AMOUNT_BAND_HIGH
        }
        if (signals.proposalAgeSeconds < HASTY_AGE_SECONDS) reasons += McpRiskReason.HASTY_APPROVAL
        if (signals.previousProposals >= PROPOSAL_BURST_PRIOR_COUNT) reasons += McpRiskReason.PROPOSAL_BURST
        if (signals.previousNewPayees > NEW_PAYEE_BURST_PRIOR_COUNT ||
            (signals.newPayee == true && signals.previousNewPayees == NEW_PAYEE_BURST_PRIOR_COUNT)
        ) {
            reasons += McpRiskReason.NEW_PAYEE_BURST
        }
        if (signals.newPayee == null) reasons += McpRiskReason.PAYEE_UNKNOWN
        val score = reasons.sumOf { it.weight }.coerceAtMost(MAX_SCORE)
        return McpShadowAssessment(verdictFor(score), score, reasons, MODEL_VERSION)
    }

    fun verdictFor(score: Int): FraudVerdict = when {
        score >= DECLINE_SCORE -> FraudVerdict.DECLINE
        score >= REVIEW_SCORE -> FraudVerdict.REVIEW
        score >= CHALLENGE_SCORE -> FraudVerdict.CHALLENGE
        else -> FraudVerdict.ALLOW
    }
}
