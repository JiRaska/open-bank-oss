// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.legal.deadline

import com.openbank.libs.domain.calendar.BusinessDayConvention
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure evaluator for jurisdiction-pack deadlines (ADR-0395 D3). No I/O, no clock.
 *
 * Counting follows the Czech civil-procedure convention the CZ pack cites: the anchor day itself
 * is not counted, so `n` calendar days end on anchor + n, `n` working days end on the n-th working
 * day after the anchor, and `n` months end on the same-numbered day n months later, or the last
 * day of that month when it has no such day (`LocalDate.plusMonths`). The anchor date is the
 * anchor event's civil date in the pack zone.
 */
class LegalDeadlineEvaluator(private val calendars: LegalCalendarRegistry = StatutoryLegalCalendars) {

    fun evaluate(
        deadline: PackDeadline,
        source: DeadlineSource,
        anchor: DeadlineAnchor,
        endShift: PeriodEndShift = PeriodEndShift.None,
    ): DeadlineResult {
        val zone = parseZone(deadline.zone)
            ?: return DeadlineResult.Invalid("unknown zone '${deadline.zone}'", source)
        val verification = DeadlineVerification.fromWire(deadline.verification)
            ?: return DeadlineResult.Invalid("unknown verification '${deadline.verification}'", source)
        val ctx = Context(
            deadline,
            source,
            anchorDate(anchor, zone),
            DeadlineProvenance(source, deadline.rule, deadline.anchor, deadline.calendar, zone, verification),
        )
        return when (deadline.rule) {
            RULE_WORKING_DAYS -> workingDays(ctx)
            RULE_CALENDAR_DAYS -> fixed(ctx, endShift) { date, n -> date.plusDays(n.toLong()) }
            RULE_MONTHS -> fixed(ctx, endShift) { date, n -> date.plusMonths(n.toLong()) }
            RULE_COURT_SET -> courtSet(ctx)
            else -> DeadlineResult.Unsupported("unsupported deadline rule '${deadline.rule}'", source)
        }
    }

    private class Context(
        val deadline: PackDeadline,
        val source: DeadlineSource,
        val anchorDate: LocalDate,
        val provenance: DeadlineProvenance,
    )

    private fun workingDays(ctx: Context): DeadlineResult {
        val amount = positiveAmount(ctx) ?: return invalidAmount(ctx)
        val calendarId = ctx.deadline.calendar
            ?: return DeadlineResult.Unsupported("working-day period without a calendar", ctx.source)
        val binding = when (val lookup = bindingCovering(calendarId, ctx.anchorDate, ctx.source)) {
            is Lookup.Refused -> return lookup.result
            is Lookup.Found -> lookup.binding
        }
        return DeadlineResult.Due(binding.calendar.addBusinessDays(ctx.anchorDate, amount), null, ctx.provenance)
    }

    private fun fixed(ctx: Context, endShift: PeriodEndShift, add: (LocalDate, Int) -> LocalDate): DeadlineResult {
        val amount = positiveAmount(ctx) ?: return invalidAmount(ctx)
        val end = add(ctx.anchorDate, amount)
        return when (endShift) {
            PeriodEndShift.None -> DeadlineResult.Due(end, null, ctx.provenance)
            is PeriodEndShift.NextWorkingDay -> {
                val binding = when (val lookup = bindingCovering(endShift.calendarId, ctx.anchorDate, ctx.source)) {
                    is Lookup.Refused -> return lookup.result
                    is Lookup.Found -> lookup.binding
                }
                val shifted = binding.calendar.roll(end, BusinessDayConvention.FOLLOWING)
                DeadlineResult.Due(shifted, end.takeIf { it != shifted }, ctx.provenance)
            }
        }
    }

    private fun courtSet(ctx: Context): DeadlineResult {
        val d = ctx.deadline
        val add = courtSetUnit(d.unit)
        val min = d.min ?: 0
        val max = d.max ?: 0
        val problem = when {
            d.calendar != null -> "court-set deadline must not name a calendar"
            min <= 0 || max <= 0 -> "court-set bounds must be positive"
            min > max -> "court-set min $min exceeds max $max"
            add == null -> "unknown court-set unit '${d.unit}'"
            else -> null
        }
        if (problem != null || add == null) return DeadlineResult.Invalid(problem.orEmpty(), ctx.source)
        return DeadlineResult.CourtSetBounds(
            add(ctx.anchorDate, min.toLong()),
            add(ctx.anchorDate, max.toLong()),
            ctx.provenance,
        )
    }

    private fun courtSetUnit(unit: String?): ((LocalDate, Long) -> LocalDate)? = when (unit) {
        "days" -> LocalDate::plusDays
        "weeks" -> LocalDate::plusWeeks
        "months" -> LocalDate::plusMonths
        else -> null
    }

    private sealed interface Lookup {
        class Found(val binding: LegalCalendarBinding) : Lookup

        class Refused(val result: DeadlineResult.Unsupported) : Lookup
    }

    /** The binding, or the Unsupported result explaining why it cannot be used. */
    private fun bindingCovering(calendarId: String, from: LocalDate, source: DeadlineSource): Lookup {
        val binding = calendars.resolve(calendarId)
            ?: return Lookup.Refused(DeadlineResult.Unsupported("calendar '$calendarId' is not modelled", source))
        if (from < binding.validFrom) {
            return Lookup.Refused(
                DeadlineResult.Unsupported(
                    "calendar '$calendarId' is bound only from ${binding.validFrom}, anchor is $from",
                    source,
                ),
            )
        }
        return Lookup.Found(binding)
    }

    private fun positiveAmount(ctx: Context): Int? = ctx.deadline.amount?.takeIf { it > 0 }

    private fun invalidAmount(ctx: Context) =
        DeadlineResult.Invalid("amount must be a positive integer, was ${ctx.deadline.amount}", ctx.source)

    private fun parseZone(zone: String): ZoneId? = try {
        ZoneId.of(zone)
    } catch (_: DateTimeException) {
        null
    }

    private fun anchorDate(anchor: DeadlineAnchor, zone: ZoneId): LocalDate = when (anchor) {
        is DeadlineAnchor.OnDate -> anchor.date
        is DeadlineAnchor.AtInstant -> anchor.instant.atZone(zone).toLocalDate()
    }

    companion object {
        const val RULE_WORKING_DAYS = "working-days-after"
        const val RULE_CALENDAR_DAYS = "calendar-days-after"
        const val RULE_MONTHS = "months-after"
        const val RULE_COURT_SET = "court-set"
    }
}
