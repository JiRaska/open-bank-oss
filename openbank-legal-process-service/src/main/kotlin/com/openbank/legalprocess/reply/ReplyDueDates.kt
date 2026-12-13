// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.reply

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.Period
import java.time.format.DateTimeParseException

/** STATUTORY: a deadline the law sets for a bank-initiated notice (e.g. o.s.ř. §304c(1)). */
enum class DueDateSource { REQUEST, JURISDICTION_PACK, CONFIGURED_DEFAULT, STATUTORY }

data class ReplyDueDate(val date: LocalDate, val source: DueDateSource)

/**
 * Reply deadline. Order of precedence:
 *  1. a date the authority set in the request itself (entered by the officer),
 *  2. the `disclosure-scope` rule's `deadline` in the CZ jurisdiction pack, when the pack is
 *     mounted and the deadline is set (ISO-8601 period such as `P15D`),
 *  3. the configured default (`legal.reply.default-due-days`, calendar days).
 *
 * Days count from the legal delivery date when known, else from the day the bank recorded the
 * receipt. Weekend and public-holiday shifting is NOT modelled (same gap as delivery fiction).
 */
class ReplyDueDates(private val packDeadline: Period?, private val defaultDays: Int) {
    init {
        require(defaultDays in 1..MAX_DAYS) { "legal.reply.default-due-days must be 1..$MAX_DAYS" }
    }

    val packConfigured: Boolean get() = packDeadline != null

    fun due(requested: LocalDate?, start: LocalDate): ReplyDueDate = when {
        requested != null -> ReplyDueDate(requested, DueDateSource.REQUEST)
        packDeadline != null -> ReplyDueDate(start.plus(packDeadline), DueDateSource.JURISDICTION_PACK)
        else -> ReplyDueDate(start.plusDays(defaultDays.toLong()), DueDateSource.CONFIGURED_DEFAULT)
    }

    companion object {
        const val MAX_DAYS = 180
        private const val RULE_ID = "disclosure-scope"

        /**
         * Reads the deadline from a jurisdiction pack (schema jurisdiction-pack:1). A pack that is
         * present but unreadable, of the wrong jurisdiction, or carrying a malformed deadline is a
         * startup failure — never a silent fall-back to the default.
         */
        fun packDeadline(path: Path, mapper: ObjectMapper = ObjectMapper()): Period? {
            val pack: JsonNode = Files.newInputStream(path).use(mapper::readTree)
            check(pack.path("jurisdiction").asText() == "CZ") { "Reply jurisdiction pack must be CZ" }
            val rule = pack.path("rules").firstOrNull { it.path("id").asText() == RULE_ID } ?: return null
            val deadline = rule.path("deadline")
            if (deadline.isNull || deadline.isMissingNode) return null
            val period = try {
                Period.parse(deadline.asText())
            } catch (failure: DateTimeParseException) {
                throw IllegalStateException(
                    "Jurisdiction pack deadline for $RULE_ID is not an ISO-8601 period",
                    failure,
                )
            }
            check(!period.isNegative && !period.isZero) { "Jurisdiction pack deadline must be positive" }
            return period
        }
    }
}
