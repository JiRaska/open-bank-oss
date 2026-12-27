// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.domain.model

import java.math.BigDecimal

/** What an amount column of a dispute, NUMERIC(20,4), keeps without rounding. */
private const val MAX_INTEGER_DIGITS = 16
private const val MAX_FRACTION_DIGITS = 4

/**
 * Refuses an amount from a request that is not positive or that the database cannot keep exactly.
 * It looks at the digits and the scale only and never writes the value out.
 */
fun requireDisputeAmount(field: String, amount: BigDecimal) {
    val integerDigits = amount.precision().toLong() - amount.scale()
    require(
        amount.signum() > 0 && integerDigits <= MAX_INTEGER_DIGITS && amount.scale() <= MAX_FRACTION_DIGITS,
    ) {
        "$field must be positive, with at most $MAX_INTEGER_DIGITS digits before the decimal point " +
            "and $MAX_FRACTION_DIGITS after it"
    }
}
