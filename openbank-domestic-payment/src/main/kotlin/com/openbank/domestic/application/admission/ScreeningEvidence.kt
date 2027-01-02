// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.admission

import com.openbank.domestic.application.port.out.ListMatch
import com.openbank.domestic.application.port.out.ScreenedName
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.admission.AdmissionEvidence

/**
 * What a sanctions review shows the person who decides it: status and score of each screened role, and
 * every list entry the name matched. The screened name itself is never in it: the evidence travels in an
 * event several services read, and the reviewer has the payment.
 */
object ScreeningEvidence {
    /** What one [AdmissionEvidence] holds besides status, score and matched entity of two roles. */
    private const val MAX_VALUES = 10
    private const val INDEX_DIGITS = 2
    private const val SEPARATOR = "; "

    /** The evidence key of the value number [index], from 1, that lists the entries [role] matched. */
    fun entriesKey(role: String, index: Int): String = "${role}_matches_${index.toString().padStart(INDEX_DIGITS, '0')}"

    /** Entries beyond what fits are cut, never an error; [showsAll] says whether that happened. */
    fun of(results: List<ScreenedName>): AdmissionEvidence = AdmissionEvidence.of(
        buildMap {
            results.forEach { screened ->
                val role = screened.result.role.name.lowercase()
                put("${role}_status", screened.result.status.name)
                put("${role}_score", screened.result.score.toString())
                if (screened.result.status != ScreeningMatchStatus.CLEAR) {
                    val matched = screened.strongestFirst().firstOrNull()?.name ?: screened.result.matchedEntity
                    matched?.let { put("${role}_matched_entity", it.take(AdmissionEvidence.MAX_VALUE_LENGTH)) }
                    values(screened).take(room(screened, results)).forEachIndexed { index, value ->
                        put(entriesKey(role, index + 1), value.take(AdmissionEvidence.MAX_VALUE_LENGTH))
                    }
                }
            }
        },
    )

    /** Whether [of] shows every entry of every match in full. Nobody can decide on an entry they are not shown. */
    fun showsAll(results: List<ScreenedName>): Boolean = results.filter { it.isMatch() }.all { screened ->
        val values = values(screened)
        values.size in 1..room(screened, results) &&
            values.all { it.length <= AdmissionEvidence.MAX_VALUE_LENGTH } &&
            screened.matches.all { !it.name.isNullOrBlank() }
    }

    /** How many values [screened] may use: its equal share, and what the other roles leave of theirs. */
    private fun room(screened: ScreenedName, results: List<ScreenedName>): Int {
        val share = MAX_VALUES / results.size
        return MAX_VALUES - results.filter { it !== screened }.sumOf { minOf(values(it).size, share) }
    }

    /** The entries of [screened] in as few evidence values as they fit, each entry whole in one of them. */
    private fun values(screened: ScreenedName): List<String> =
        screened.strongestFirst().map(::line).fold(emptyList()) { values, line ->
            val joined = values.lastOrNull()?.let { it + SEPARATOR + line }
            if (joined != null && joined.length <= AdmissionEvidence.MAX_VALUE_LENGTH) {
                values.dropLast(1) + joined
            } else {
                values + line
            }
        }

    private fun ScreenedName.isMatch(): Boolean =
        result.status != ScreeningMatchStatus.CLEAR && result.status != ScreeningMatchStatus.WHITELISTED

    /** Equal scores are ordered by text, so the order in which the service lists the entries changes nothing. */
    private fun ScreenedName.strongestFirst(): List<ListMatch> =
        matches.sortedWith(compareByDescending<ListMatch> { it.score ?: 0.0 }.thenBy { line(it) })

    /**
     * List, entry id, name and score. Short, so that ten entries of ordinary length fit for each name.
     * The texts are quoted, so two different entries, or sets of entries, never read the same.
     */
    private fun line(entry: ListMatch): String =
        "${quoted(entry.listType)} ${quoted(entry.entryId)} ${quoted(entry.name)} ${entry.score ?: "none"}"

    private fun quoted(text: String?): String =
        text?.let { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" } ?: "none"
}
