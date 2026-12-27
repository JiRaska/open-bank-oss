// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.domain.model

import com.openbank.libs.fincrime.AmlCaseSeverity
import java.time.Instant
import java.util.UUID

enum class ScreeningCaseVerdict { HOLD, REJECT }

enum class ScreeningDecisionOutcome { CLEARED, BLOCKED }

/**
 * One stop of an MT103 by sanctions screening and the compliance case that goes with it (#15724).
 *
 * A HOLD is decided by its case. That case is opened by the held-payment intake of aml-service, because
 * only such a case needs two people to decide it (ADR-0374). A REJECT is final, and its case only informs.
 *
 * [findings] identify what was found. A cleared hold lets the message go on only while a new screening
 * finds nothing else.
 */
data class ScreeningCase(
    val id: UUID,
    val messageId: UUID,
    val verdict: ScreeningCaseVerdict,
    val alertCode: String,
    val riskLevel: AmlCaseSeverity,
    val alertDetail: String?,
    val matchedEntity: String?,
    val findings: Set<String>,
    val createdAt: Instant,
    val caseAttempts: Int = 0,
    val decision: ScreeningDecisionOutcome? = null,
    /** Which hold of this message it is, from 1. Null for a REJECT, and for a HOLD not stored yet. */
    val review: Int? = null,
    /** The event that asks for the case of a hold, kept until that case is open. */
    val heldEvent: String? = null,
) {
    /** The case's idempotency key. */
    val caseKey: String
        get() = when (verdict) {
            ScreeningCaseVerdict.HOLD -> holdKey(messageId, checkNotNull(review) { "a hold has no number yet" })
            ScreeningCaseVerdict.REJECT -> "aml-swift-$messageId:$id"
        }

    companion object {
        const val RAIL = "SWIFT"
        private const val HOLD_KEY_PREFIX = "payment-hold:swift:"

        /** aml-service derives the same key from the event and refuses any other. */
        private fun holdKey(messageId: UUID, review: Int): String =
            "$HOLD_KEY_PREFIX$messageId" + if (review > 1) ":$review" else ""

        /** Message id and hold number named by [key], or null when it is not the key of a hold of this rail. */
        fun parseHoldKey(key: String): Pair<UUID, Int>? {
            if (!key.startsWith(HOLD_KEY_PREFIX)) return null
            val parts = key.removePrefix(HOLD_KEY_PREFIX).split(":")
            val messageId = runCatching { UUID.fromString(parts[0]) }.getOrNull() ?: return null
            val review = if (parts.size == 1) 1 else parts[1].toIntOrNull() ?: return null
            // Exactly the key this rail writes: ":1", "+2" or a third part name no hold.
            return (messageId to review).takeIf { review >= 1 && holdKey(messageId, review) == key }
        }
    }
}
