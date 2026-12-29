// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.domain.model

import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.gdpr.ErasureReport
import java.time.Instant
import java.util.UUID

/** Why a party may not be erased yet. The message tells the administrator what has to happen first. */
enum class ErasureBlocker(val message: String) {
    OPEN_ACCOUNT("the party still owns an account that is not closed"),
    OPEN_LOAN("the party still has a loan or a loan application that is not finished"),

    // Not named further: an administrator may erase but may not read the protection status (ADR-0397 D5).
    REQUEST_IN_PROGRESS("account-service still holds an unfinished request of the party"),
    LEGAL_HOLD("a legal hold is in force"),
}

class PartyErasureBlockedException(val blockers: List<ErasureBlocker>) :
    Conflict("The party cannot be erased: " + blockers.joinToString("; ") { it.message })

/** Between the questions to other services and the erasure, a merge changed whom the request concerns. */
class PartyErasureGroupChangedException :
    Conflict("The party was merged with another one during the request; nothing was erased. Repeat the request")

/**
 * An erased duplicate still points at a party that is in use, or the request names another survivor than the
 * merge does. Erasing the one erases the other, so the request has to name it.
 */
class PartyErasureSurvivorNotConfirmedException(survivorId: UUID) :
    Conflict(
        "The request would also erase party $survivorId, into which this party was merged; nothing was erased. " +
            "Repeat it with survivorId=$survivorId only if that party is to be erased too",
    )

/** A report that cannot be the answer to an erasure. It goes to the dead-letter topic, not into the record. */
class RejectedErasureReportException(message: String) : IllegalArgumentException(message)

/** Data that arrives for a party after its erasure is refused, so that it does not come back. */
class ErasedPartyException : Conflict("The party has been erased")

class PartyErasureHoldConflictException(message: String) : Conflict(message)

enum class ErasureHoldReason { LITIGATION, COMPLAINT_OR_DISPUTE, AUTHORITY_REQUEST, AML_INVESTIGATION }

/** Blocks erasure of one party until it is released. [reference] is a case number, never its facts. */
data class PartyErasureHold(
    val id: UUID,
    val partyId: UUID,
    val reason: ErasureHoldReason,
    val reference: String,
    val placedBy: String,
    val placedAt: Instant,
    val releasedBy: String? = null,
    val releasedAt: Instant? = null,
)

/**
 * What is known about one erasure. [missing] lists the services that had to answer and have not. Answers to an
 * earlier erasure of the party do not count.
 */
data class PartyErasureStatus(
    val partyId: UUID,
    val erasedAt: Instant,
    val reports: List<ErasureReport>,
    /** Answers to earlier erasures of the same id, newest first. */
    val earlierReports: List<ErasureReport>,
    val missing: List<String>,
    val mergedParties: List<MergedPartyErasure> = emptyList(),
) {
    /** Says nothing about services that are not expected to answer. */
    val allExpectedAnswered get() = missing.isEmpty() && mergedParties.all { it.missing?.isEmpty() == true }
}

/** Another id of the same person. [missing] is null when this id has not been erased. */
data class MergedPartyErasure(val partyId: UUID, val missing: List<String>?)
