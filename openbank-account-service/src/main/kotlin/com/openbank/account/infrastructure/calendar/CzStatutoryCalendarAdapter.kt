// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.calendar

import com.openbank.account.application.port.out.StatutoryCalendarPort
import com.openbank.libs.domain.calendar.BusinessCalendar
import jakarta.enterprise.context.ApplicationScoped

/**
 * Statutory working days = not a weekend and not a Czech public holiday (zákon č. 245/2000 Sb.).
 * libs-domain models no dedicated statutory calendar today; `BusinessCalendar.certis()` is
 * documented there as "the Czech public-holiday set", which is the same set. TODO(#18068): give
 * libs-domain a named CZ statutory calendar so a future CERTIS-only closure day cannot leak into
 * a court deadline.
 */
@ApplicationScoped
class CzStatutoryCalendarAdapter : StatutoryCalendarPort {
    override fun czStatutory(): BusinessCalendar = BusinessCalendar.certis()
}
