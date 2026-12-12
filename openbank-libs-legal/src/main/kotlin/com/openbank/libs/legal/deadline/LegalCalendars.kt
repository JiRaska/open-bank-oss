// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.legal.deadline

import com.openbank.libs.domain.calendar.BusinessCalendar
import java.time.LocalDate

/**
 * A pack calendar id bound to a [BusinessCalendar] for a bounded period (ADR-0395 D3).
 *
 * [validFrom] is the first date for which the binding's holiday set is known to equal the
 * statutory one; a deadline whose counting window starts earlier is Unsupported rather than
 * counted against a holiday set that did not then apply.
 */
data class LegalCalendarBinding(val id: String, val calendar: BusinessCalendar, val validFrom: LocalDate)

/** Port: resolve a jurisdiction-pack calendar id. `null` means the calendar does not exist. */
fun interface LegalCalendarRegistry {
    fun resolve(calendarId: String): LegalCalendarBinding?
}

/**
 * Statutory calendars the shared domain library already models.
 *
 * `CZ-STATUTORY` (Czech "pracovní den": not a Saturday, Sunday or public holiday under Act
 * 245/2000 Coll.) is bound to [BusinessCalendar.certis]. Its holiday set equals the Act's list of
 * state and other holidays only since Good Friday became a holiday on 2016-01-01, hence
 * [LegalCalendarBinding.validFrom]. SK and DE statutory calendars are not modelled in
 * `openbank-libs-domain`, so they are deliberately absent and resolve to Unsupported.
 */
object StatutoryLegalCalendars : LegalCalendarRegistry {
    const val CZ_STATUTORY = "CZ-STATUTORY"

    /** Act 245/2000 Coll. lists Good Friday as a holiday from this year (CERTIS always does). */
    private const val CZ_GOOD_FRIDAY_HOLIDAY_YEAR = 2016

    private val CZ_GOOD_FRIDAY_HOLIDAY_FROM: LocalDate = LocalDate.ofYearDay(CZ_GOOD_FRIDAY_HOLIDAY_YEAR, 1)

    private val bindings = mapOf(
        CZ_STATUTORY to LegalCalendarBinding(CZ_STATUTORY, BusinessCalendar.certis(), CZ_GOOD_FRIDAY_HOLIDAY_FROM),
    )

    override fun resolve(calendarId: String): LegalCalendarBinding? = bindings[calendarId]
}
