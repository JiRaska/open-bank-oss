// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.domain.model

import com.openbank.libs.domain.error.ResourceConflictException
import java.time.Instant

/** The scheme's recorded answer to a submitted payment. */
enum class SchemeVerdict { ACCEPTED, REJECTED }

/**
 * What is durably known about handing a payment to the scheme (#19423). Internal persistence facts, not
 * fields of the public payment aggregate.
 *
 * [tracked] is false for a payment that a release without this marker validated. An empty [claimedAt]
 * then proves nothing: the payment may have been sent.
 */
data class SepaSchemeDispatch(
    val tracked: Boolean,
    val claimedAt: Instant? = null,
    val verdict: SchemeVerdict? = null,
    val reasonCode: String? = null,
) {
    val mayHaveBeenSent: Boolean get() = claimedAt != null || !tracked

    /**
     * Judges a lifecycle write under the aggregate's row lock. [answer] is the scheme's verdict this
     * write carries, null for every other writer (customer, operator, screening).
     *
     * A payment that may have been sent fails only when the scheme rejected it, and leaves VALIDATED
     * only on the scheme's answer.
     */
    fun validateTransition(from: SepaPaymentStatus, to: SepaPaymentStatus, answer: SchemeVerdict?) {
        if (verdict != null && answer != null && verdict != answer) {
            refuse("The scheme's recorded answer cannot be replaced")
        }
        val beforeScheme = from == SepaPaymentStatus.RECEIVED || from == SepaPaymentStatus.HELD
        if (beforeScheme || !mayHaveBeenSent) return
        val allowed = when (to) {
            SepaPaymentStatus.REJECTED -> (verdict ?: answer) == SchemeVerdict.REJECTED
            SepaPaymentStatus.CANCELLED -> false
            SepaPaymentStatus.PROCESSING -> answer == SchemeVerdict.ACCEPTED
            else -> true
        }
        if (!allowed) {
            refuse("The payment may have been sent to the scheme; $from -> $to needs reconciliation first")
        }
    }

    private fun refuse(message: String): Nothing = throw ResourceConflictException(message)
}
