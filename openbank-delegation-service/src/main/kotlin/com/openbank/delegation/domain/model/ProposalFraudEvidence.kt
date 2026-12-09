// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.fincrime.FraudVerdict

/** Approval-time evidence. The independent shadow verdict never controls the proposal lifecycle. */
sealed interface ProposalFraudEvidence {
    data class Assessed(
        val verdict: FraudVerdict,
        val ruleVersion: String,
        val shadowVerdict: FraudVerdict,
        val shadowScore: Int,
        val shadowReasons: List<String>,
        val shadowModelVersion: String,
    ) : ProposalFraudEvidence {
        init {
            require(verdict != FraudVerdict.UNKNOWN && shadowVerdict != FraudVerdict.UNKNOWN) {
                "UNKNOWN is not a producer verdict"
            }
            requireVersion(ruleVersion, "ruleVersion")
            requireVersion(shadowModelVersion, "shadowModelVersion")
            require(shadowScore in 0..MAX_FRAUD_SCORE) { "shadowScore must be between 0 and $MAX_FRAUD_SCORE" }
            require(shadowReasons.size <= MAX_REASONS && shadowReasons.all { it.matches(REASON) }) {
                "shadowReasons must be bounded uppercase reason codes"
            }
        }

        private companion object {
            const val MAX_REASONS = 16
            val REASON = Regex("^[A-Z][A-Z0-9_]{0,63}$")
        }
    }

    data class Unavailable(val cause: UnavailableCause) : ProposalFraudEvidence

    enum class UnavailableCause {
        TIMEOUT,
        ERROR,
        MALFORMED_RESPONSE,
    }
}

private const val MAX_FRAUD_SCORE = 100
private const val MAX_VERSION_LENGTH = 64

private fun requireVersion(value: String, field: String) {
    require(value.isNotBlank() && value.length <= MAX_VERSION_LENGTH) {
        "$field must be 1..$MAX_VERSION_LENGTH non-blank characters"
    }
}
