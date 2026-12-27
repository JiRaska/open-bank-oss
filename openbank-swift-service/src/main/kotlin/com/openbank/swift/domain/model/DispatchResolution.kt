// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.domain.model

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What the scheme said about an MT103 that may have been sent. */
enum class SchemeAnswer {
    /** The scheme accepted it: the message is booked, once. */
    SENT,

    /** The scheme provably never received it: the message goes through every check again. */
    NOT_SENT,

    /** The scheme refused it: the message is rejected. */
    REFUSED,
}

enum class DispatchResolutionStatus { PROPOSED, APPROVED, DECLINED }

/** A debit that looks like the payment, and why the person who decided says that it is another one. */
data class UnrelatedDebit(val transactionId: UUID, val reason: String)

/**
 * One answer of the scheme to the question whether a held MT103 was sent (#15724): recorded by one
 * person with its evidence, decided by a different one. [schemeDispatchedAt] binds it to one submission.
 */
data class DispatchResolution(
    val id: UUID,
    val messageId: UUID,
    val answer: SchemeAnswer,
    val evidenceReference: String,
    val schemeDispatchedAt: Instant,
    val status: DispatchResolutionStatus,
    val proposedBy: String,
    val proposedByPerson: String,
    val proposedAt: Instant,
    val decidedBy: String? = null,
    val decidedByPerson: String? = null,
    val decidedAt: Instant? = null,
    val decisionNote: String? = null,
    val unrelatedDebits: List<UnrelatedDebit> = emptyList(),
) {
    companion object {
        const val MIN_TEXT = 3
        const val MAX_TEXT = 500
        const val MAX_UNRELATED = 20

        /** A younger submission may still be running, so nobody can know its result yet. */
        val MIN_CLAIM_AGE: Duration = Duration.ofMinutes(15)
    }
}
