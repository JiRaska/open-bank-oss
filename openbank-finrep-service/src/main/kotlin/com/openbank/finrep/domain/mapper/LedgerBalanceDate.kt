// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.mapper

import java.time.LocalDate
import java.time.YearMonth

/**
 * The ledger answers a closing balance for the end of the month that contains the date. A figure another
 * service states at the date itself is therefore comparable with it at month end only.
 */
internal fun LocalDate.isMonthEnd(): Boolean = this == monthEnd()

/** The date a closing balance read for this date actually describes. */
internal fun LocalDate.monthEnd(): LocalDate = YearMonth.from(this).atEndOfMonth()
