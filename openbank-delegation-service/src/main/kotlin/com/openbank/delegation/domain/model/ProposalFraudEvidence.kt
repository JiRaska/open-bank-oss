// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

/**
 * ADR-0384 D5: fraud-service's verdict on an MCP proposal, attached to the approval record and the
 * `PaymentProposalApproved` event as EVIDENCE. Exactly one of two shapes, so an outage can never
 * be mistaken for a clean score: [Assessed] carries what fraud-service said, [Unavailable] says why
 * nothing was obtained (`verdict_unavailable`).
 */
sealed interface ProposalFraudEvidence {
    val mode: FraudVerdictMode

    data class Assessed(
        override val mode: FraudVerdictMode,
        /** fraud-service's verdict name: ALLOW, CHALLENGE, REVIEW or DECLINE. */
        val verdict: String,
        val modelVersion: String,
        val reasons: List<String>,
    ) : ProposalFraudEvidence {
        init {
            require(verdict in VERDICTS) { "unknown fraud verdict" }
            require(modelVersion.isNotBlank() && modelVersion.length <= MAX_TEXT) {
                "model version must be 1..$MAX_TEXT"
            }
            require(
                reasons.size <= MAX_REASONS &&
                    reasons.all {
                        REASON.matches(it)
                    },
            ) { "reason codes must be bounded codes" }
        }
    }

    data class Unavailable(override val mode: FraudVerdictMode, val cause: UnavailableCause) : ProposalFraudEvidence

    /** Bounded why-not, for the record and the `outcome` metric label. */
    enum class UnavailableCause { TIMEOUT, ERROR, MALFORMED_RESPONSE, DISABLED }

    companion object {
        const val STATUS_ASSESSED = "ASSESSED"
        const val STATUS_UNAVAILABLE = "VERDICT_UNAVAILABLE"
        val VERDICTS = setOf("ALLOW", "CHALLENGE", "REVIEW", "DECLINE")
        private const val MAX_TEXT = 64
        private const val MAX_REASONS = 16
        private val REASON = Regex("^[A-Z][A-Z_]{1,47}$")
    }
}

/**
 * Whether the approval path honours the fraud verdict. Default [SHADOW] (owner decision, #16605
 * section 5): computed, recorded, measured, never shown to the customer and never blocking.
 * [ENFORCE] exists so the flip is a config change later, and is refused at startup today
 * ([com.openbank.delegation.application.usecase.ProposalFraudGate]).
 */
enum class FraudVerdictMode { SHADOW, ENFORCE }
