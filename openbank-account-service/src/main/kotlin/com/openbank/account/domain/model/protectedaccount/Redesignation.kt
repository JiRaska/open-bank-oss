// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.protectedaccount

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * o.s.ř. §304c(4): once a protected account is established, the bank may call on the debtor to
 * designate a new source (enforced) account at this bank. The call starts a deadline ([dueBy],
 * computed by the caller from the jurisdiction pack or the documented configuration default and
 * frozen here with its [deadlineBasis]); the debtor's signed designation is recorded by one
 * identity and confirmed by a different one before the enforced account switches.
 *
 * Only the CURRENT cycle is held on the aggregate. A completed cycle is replaced by the next
 * call; the outbox events of every cycle are the history.
 */
data class Redesignation(
    val status: RedesignationStatus,
    val requestedBy: String,
    val requestedOn: LocalDate,
    /** Reference of the bank's written call to the debtor. */
    val letterReference: String,
    val dueBy: LocalDate,
    /** Where [dueBy] came from (pack requirement + revision, or configuration) and its verification. */
    val deadlineBasis: String,
    val requestedAt: Instant,
    val designation: Designation? = null,
    val lastRejection: Rejection? = null,
    val completion: RedesignationCompletion? = null,
    val escalatedAt: Instant? = null,
) {
    val open: Boolean get() = status != RedesignationStatus.COMPLETED

    init {
        require(requestedBy.isNotBlank()) { "requester identity is required" }
        require(letterReference.isNotBlank()) { "letterReference is required" }
        require(letterReference.length <= MAX_REF) { "letterReference exceeds $MAX_REF characters" }
        require(dueBy.isAfter(requestedOn)) { "the re-designation deadline must fall after the call" }
        require((status == RedesignationStatus.DESIGNATED) == (designation != null)) {
            "a pending designation exists exactly while DESIGNATED"
        }
        require((status == RedesignationStatus.COMPLETED) == (completion != null)) {
            "completion must be present exactly when COMPLETED"
        }
    }

    companion object {
        const val MAX_REF = 128
    }
}

enum class RedesignationStatus {
    /** The bank has called on the debtor; no designation recorded yet (or the last was rejected). */
    REQUESTED,

    /** The debtor's signed designation is recorded and awaits a second identity. */
    DESIGNATED,

    /** Confirmed; the enforced account switched. */
    COMPLETED,
}

/** The debtor's signed designation as recorded by the maker. */
data class Designation(val accountId: UUID, val by: String, val documentReference: String, val at: Instant) {
    init {
        require(by.isNotBlank()) { "designation recorder identity is required" }
        require(documentReference.isNotBlank()) { "the debtor's signed designation document reference is required" }
        require(documentReference.length <= Redesignation.MAX_REF) {
            "documentReference exceeds ${Redesignation.MAX_REF} characters"
        }
    }
}

data class RedesignationCompletion(
    val designation: Designation,
    val confirmedBy: String,
    val previousEnforcedAccountId: UUID?,
    val completedOn: LocalDate,
    val at: Instant,
)

/** A computed re-designation deadline, frozen on the aggregate together with its provenance. */
data class RedesignationDeadline(val dueBy: LocalDate, val basis: String)
