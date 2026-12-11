// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.legal.deadline

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * A requirement's `deadline` object exactly as the jurisdiction-pack-v1 schema carries it
 * (`deadlineFixed` or `deadlineCourtSet`). Fields stay raw strings so a rule this library does
 * not know is answered as [DeadlineResult.Unsupported] instead of failing to deserialize.
 */
data class PackDeadline(
    val rule: String,
    val anchor: String,
    val zone: String,
    val verification: String,
    val calendar: String? = null,
    val amount: Int? = null,
    val min: Int? = null,
    val max: Int? = null,
    val unit: String? = null,
)

/** Which requirement of which pack revision a deadline was taken from. */
data class DeadlineSource(
    val requirementId: String,
    val provision: String,
    val jurisdiction: String,
    val packRevision: String,
)

/** Pack `verification` vocabulary; an unverified rule still computes, the caller sees it. */
enum class DeadlineVerification(val wire: String) {
    VERIFIED("verified"),
    DERIVED("derived"),
    UNVERIFIED("unverified"),
    ;

    companion object {
        fun fromWire(value: String): DeadlineVerification? = entries.firstOrNull { it.wire == value }
    }
}

/** Provenance attached to every computed answer. */
data class DeadlineProvenance(
    val source: DeadlineSource,
    val rule: String,
    val anchor: String,
    val calendar: String?,
    val zone: ZoneId,
    val verification: DeadlineVerification,
)

/** When the anchor event happened. An instant is converted to the legal date in the pack zone. */
sealed interface DeadlineAnchor {
    data class AtInstant(val instant: Instant) : DeadlineAnchor

    data class OnDate(val date: LocalDate) : DeadlineAnchor
}

/**
 * Whether a calendar-day or month period ending on a non-working day moves to the next working
 * day (the o.s.ř. §57(2) style rule). Whether that rule governs a bank's statutory deadlines is
 * an open legal question, so the default is [None]: never shift unless the pack says so.
 * Working-day periods always end on a working day and are never shifted.
 */
sealed interface PeriodEndShift {
    data object None : PeriodEndShift

    data class NextWorkingDay(val calendarId: String) : PeriodEndShift
}

/** Outcome of evaluating one pack deadline. Nothing is ever guessed silently. */
sealed interface DeadlineResult {
    /** The last day of the period (inclusive), in the pack zone. */
    data class Due(val dueDate: LocalDate, val shiftedFrom: LocalDate?, val provenance: DeadlineProvenance) :
        DeadlineResult

    /** The court fixes the date; these are the statutory bounds it must lie within (inclusive). */
    data class CourtSetBounds(val earliest: LocalDate, val latest: LocalDate, val provenance: DeadlineProvenance) :
        DeadlineResult

    /** A well-formed rule this library cannot evaluate honestly (unknown rule or calendar). */
    data class Unsupported(val reason: String, val source: DeadlineSource) : DeadlineResult

    /** The deadline object contradicts the schema (bad zone, amount, bounds, verification). */
    data class Invalid(val reason: String, val source: DeadlineSource) : DeadlineResult
}
