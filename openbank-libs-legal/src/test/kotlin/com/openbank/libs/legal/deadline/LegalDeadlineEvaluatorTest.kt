// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.legal.deadline

import com.openbank.libs.domain.calendar.BusinessCalendar
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class LegalDeadlineEvaluatorTest {
    private val evaluator = LegalDeadlineEvaluator()
    private val source = DeadlineSource("req", "o.s.r. s.304c(1)", "CZ", "2026.11.0")

    // Mirrors openbank-libs/governance/legal-process/CZ.json (requirement deadlines).
    internal val protectedAccount = PackDeadline(
        rule = "working-days-after",
        amount = 5,
        anchor = "protected-account-request",
        calendar = "CZ-STATUTORY",
        zone = "Europe/Prague",
        verification = "verified",
    )
    internal val payoutAfterLegalForce = PackDeadline(
        rule = "calendar-days-after",
        amount = 1,
        anchor = "legal-force-notice-delivery",
        zone = "Europe/Prague",
        verification = "verified",
    )
    internal val laterCredits = PackDeadline(
        rule = "months-after",
        amount = 6,
        anchor = "order-delivery",
        zone = "Europe/Prague",
        verification = "verified",
    )
    internal val isdsFiction = PackDeadline(
        rule = "calendar-days-after",
        amount = 10,
        anchor = "data-box-message-dispatch",
        zone = "Europe/Prague",
        verification = "unverified",
    )

    internal val czClaimFiling = laterCredits.copy(amount = 2, anchor = "decision-on-bankruptcy-published")
    internal val skClaimFiling = PackDeadline(
        rule = "calendar-days-after",
        amount = 45,
        anchor = "bankruptcy-declaration-published",
        zone = "Europe/Bratislava",
        verification = "verified",
    )

    // Synthetic §304e-style 7 calendar-day period (not a pack requirement today).
    private val sevenDays = payoutAfterLegalForce.copy(amount = 7, anchor = "s304e-anchor")
    private val courtSet = PackDeadline(
        rule = "court-set",
        min = 14,
        max = 28,
        unit = "days",
        anchor = "court-decision",
        zone = "Europe/Berlin",
        verification = "derived",
    )

    private fun due(deadline: PackDeadline, anchor: LocalDate, shift: PeriodEndShift = PeriodEndShift.None) =
        evaluator.evaluate(deadline, source, DeadlineAnchor.OnDate(anchor), shift)

    private fun dueDate(deadline: PackDeadline, anchor: String, shift: PeriodEndShift = PeriodEndShift.None) =
        (due(deadline, LocalDate.parse(anchor), shift) as DeadlineResult.Due).dueDate.toString()

    @Test
    fun `protected account is established within 5 CZ working days across holidays`() {
        val table = mapOf(
            "2026-06-01" to "2026-06-08", // plain week, Monday request
            "2026-04-02" to "2026-04-13", // Good Friday 3.4 + Easter Monday 6.4
            "2026-12-23" to "2027-01-04", // 24-26.12 + New Year
            "2026-05-07" to "2026-05-15", // Victory Day 8.5
            "2026-07-03" to "2026-07-13", // Cyril and Methodius 5.7 (Sun) + Jan Hus 6.7
            "2026-10-27" to "2026-11-04", // 28.10
            "2026-11-14" to "2026-11-23", // Saturday request, 17.11 holiday
        )
        table.forEach { (anchor, expected) ->
            assertThat(dueDate(protectedAccount, anchor)).describedAs(anchor).isEqualTo(expected)
        }
    }

    @Test
    fun `working-day result carries provenance`() {
        val result = due(protectedAccount, LocalDate.of(2026, 6, 1)) as DeadlineResult.Due
        assertThat(result.shiftedFrom).isNull()
        assertThat(result.provenance).isEqualTo(
            DeadlineProvenance(
                source,
                "working-days-after",
                "protected-account-request",
                "CZ-STATUTORY",
                ZoneId.of("Europe/Prague"),
                DeadlineVerification.VERIFIED,
            ),
        )
    }

    @Test
    fun `instant anchor is converted to the civil date in the pack zone`() {
        // 22:30Z on 1.6 is 00:30 on 2.6 in Prague (CEST).
        val result = evaluator.evaluate(
            protectedAccount,
            source,
            DeadlineAnchor.AtInstant(Instant.parse("2026-06-01T22:30:00Z")),
        ) as DeadlineResult.Due
        assertThat(result.dueDate).isEqualTo(LocalDate.of(2026, 6, 9))
    }

    @Test
    fun `property - working-day due date is the n-th CZ working day after the anchor`() {
        val calendar = BusinessCalendar.certis()
        var anchor = LocalDate.of(2016, 1, 1)
        while (anchor.year <= 2030) {
            for (n in 1..12) {
                val deadline = protectedAccount.copy(amount = n)
                val dueDate = (due(deadline, anchor) as DeadlineResult.Due).dueDate
                assertThat(calendar.isBusinessDay(dueDate)).isTrue()
                val counted = generateSequence(anchor.plusDays(1)) { it.plusDays(1) }
                    .takeWhile { it <= dueDate }
                    .count { calendar.isBusinessDay(it) }
                assertThat(counted).describedAs("$anchor + $n").isEqualTo(n)
            }
            anchor = anchor.plusDays(3)
        }
    }

    @Test
    fun `calendar-day periods do not shift by default`() {
        assertThat(dueDate(payoutAfterLegalForce, "2026-12-23")).isEqualTo("2026-12-24")
        assertThat(dueDate(sevenDays, "2026-12-19")).isEqualTo("2026-12-26")
        val unverified = due(isdsFiction, LocalDate.of(2026, 3, 1)) as DeadlineResult.Due
        assertThat(unverified.dueDate).isEqualTo(LocalDate.of(2026, 3, 11))
        assertThat(unverified.provenance.verification).isEqualTo(DeadlineVerification.UNVERIFIED)
    }

    @Test
    fun `calendar-day period shifts to the next working day only when asked`() {
        val shift = PeriodEndShift.NextWorkingDay("CZ-STATUTORY")
        val result = due(sevenDays, LocalDate.of(2026, 12, 19), shift) as DeadlineResult.Due
        assertThat(result.dueDate).isEqualTo(LocalDate.of(2026, 12, 28))
        assertThat(result.shiftedFrom).isEqualTo(LocalDate.of(2026, 12, 26))
        val unshifted = due(sevenDays, LocalDate.of(2026, 6, 1), shift) as DeadlineResult.Due
        assertThat(unshifted.dueDate).isEqualTo(LocalDate.of(2026, 6, 8))
        assertThat(unshifted.shiftedFrom).isNull()
    }

    @Test
    fun `month periods end on the same-numbered day or the last day of the month`() {
        assertThat(dueDate(laterCredits, "2026-03-15")).isEqualTo("2026-09-15")
        assertThat(dueDate(laterCredits, "2026-08-31")).isEqualTo("2027-02-28")
        assertThat(dueDate(laterCredits, "2027-08-31")).isEqualTo("2028-02-29")
        assertThat(dueDate(czClaimFiling, "2026-12-31")).isEqualTo("2027-02-28")
        assertThat(dueDate(laterCredits, "2026-06-30", PeriodEndShift.NextWorkingDay("CZ-STATUTORY")))
            .isEqualTo("2026-12-30")
    }

    @Test
    fun `SK insolvency 45 calendar days needs no calendar`() {
        assertThat(dueDate(skClaimFiling, "2026-01-15")).isEqualTo("2026-03-01")
    }

    @Test
    fun `court-set deadlines return statutory bounds, not a date`() {
        val days = due(courtSet, LocalDate.of(2026, 3, 2)) as DeadlineResult.CourtSetBounds
        assertThat(days.earliest).isEqualTo(LocalDate.of(2026, 3, 16))
        assertThat(days.latest).isEqualTo(LocalDate.of(2026, 3, 30))
        assertThat(days.provenance.verification).isEqualTo(DeadlineVerification.DERIVED)
        val weeks = due(courtSet.copy(min = 2, max = 4, unit = "weeks"), LocalDate.of(2026, 3, 2))
        assertThat(weeks).isEqualTo(days.copy())
        val months = due(courtSet.copy(min = 1, max = 3, unit = "months"), LocalDate.of(2026, 1, 31))
            as DeadlineResult.CourtSetBounds
        assertThat(months.earliest).isEqualTo(LocalDate.of(2026, 2, 28))
        assertThat(months.latest).isEqualTo(LocalDate.of(2026, 4, 30))
        val equalBounds = due(courtSet.copy(min = 3, max = 3), LocalDate.of(2026, 3, 2))
        assertThat(equalBounds).isInstanceOf(DeadlineResult.CourtSetBounds::class.java)
    }

    @Test
    fun `unmodelled calendars, rules and periods are Unsupported, never guessed`() {
        val cases = listOf(
            due(protectedAccount.copy(calendar = "SK-STATUTORY"), LocalDate.of(2026, 6, 1)),
            due(protectedAccount.copy(calendar = "DE-STATUTORY"), LocalDate.of(2026, 6, 1)),
            due(protectedAccount.copy(calendar = null), LocalDate.of(2026, 6, 1)),
            due(protectedAccount.copy(rule = "years-after"), LocalDate.of(2026, 6, 1)),
            due(protectedAccount, LocalDate.of(2015, 12, 1)), // before Good Friday became a CZ holiday
            due(sevenDays, LocalDate.of(2026, 6, 1), PeriodEndShift.NextWorkingDay("SK-STATUTORY")),
            due(sevenDays, LocalDate.of(2015, 6, 1), PeriodEndShift.NextWorkingDay("CZ-STATUTORY")),
        )
        cases.forEach {
            assertThat(it).isInstanceOf(DeadlineResult.Unsupported::class.java)
            assertThat((it as DeadlineResult.Unsupported).source).isEqualTo(source)
        }
    }

    @Test
    fun `schema-violating deadlines are Invalid`() {
        val cases = mapOf(
            protectedAccount.copy(zone = "Mars/Olympus") to "zone",
            protectedAccount.copy(verification = "probably") to "verification",
            protectedAccount.copy(amount = 0) to "amount",
            payoutAfterLegalForce.copy(amount = null) to "amount",
            laterCredits.copy(amount = -1) to "amount",
            courtSet.copy(min = 30) to "exceeds",
            courtSet.copy(max = null) to "positive",
            courtSet.copy(min = 0) to "positive",
            courtSet.copy(unit = "years") to "unit",
            courtSet.copy(calendar = "CZ-STATUTORY") to "calendar",
        )
        cases.forEach { (deadline, fragment) ->
            val result = due(deadline, LocalDate.of(2026, 6, 1))
            assertThat(result).describedAs(deadline.toString()).isInstanceOf(DeadlineResult.Invalid::class.java)
            assertThat((result as DeadlineResult.Invalid).reason).contains(fragment)
        }
    }

    @Test
    fun `registry binds only CZ-STATUTORY, to CERTIS, from 2016`() {
        val binding = StatutoryLegalCalendars.resolve("CZ-STATUTORY")!!
        assertThat(binding.calendar).isSameAs(BusinessCalendar.certis())
        assertThat(binding.validFrom).isEqualTo(LocalDate.of(2016, 1, 1))
        assertThat(StatutoryLegalCalendars.resolve("SK-STATUTORY")).isNull()
        assertThat(StatutoryLegalCalendars.resolve("DE-STATUTORY")).isNull()
        assertThat(DeadlineVerification.fromWire("derived")).isEqualTo(DeadlineVerification.DERIVED)
    }

    @Test
    fun `a custom registry is honoured`() {
        val weekendOnly = LegalDeadlineEvaluator {
            LegalCalendarBinding(it, BusinessCalendar.weekendOnly(), LocalDate.MIN)
        }
        val result = weekendOnly.evaluate(
            protectedAccount.copy(calendar = "TEST"),
            source,
            DeadlineAnchor.OnDate(LocalDate.of(2026, 12, 23)),
        ) as DeadlineResult.Due
        assertThat(result.dueDate).isEqualTo(LocalDate.of(2026, 12, 30))
    }
}
