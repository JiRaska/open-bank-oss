// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.error

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/**
 * Why a report could not be produced although the caller's request was right. `ANSWER_UNUSABLE`: the
 * service refused or failed the read, or its answer lacks or contradicts a fact the report needs.
 * `READ_UNAVAILABLE`: no answer at all, so the same request may succeed later.
 */
enum class FinrepErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    /** A state of the period, not an outage: the month is not closed, or its evidence failed ledger's checks. */
    LEDGER_PERIOD_NOT_ATTESTED(
        ErrorCategory.CONFLICT,
        "Ledger has no valid attested evidence for the reporting period",
    ),
    LEDGER_ANSWER_UNUSABLE(ErrorCategory.UPSTREAM_FAILURE, "Ledger's answer cannot be used for the report"),
    LEDGER_READ_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "Ledger cannot be read right now"),
    LENDING_ANSWER_UNUSABLE(ErrorCategory.UPSTREAM_FAILURE, "Lending's answer cannot be used for the report"),
    LENDING_READ_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "Lending cannot be read right now"),
    RISK_ENGINE_ANSWER_UNUSABLE(
        ErrorCategory.UPSTREAM_FAILURE,
        "The risk engine's answer cannot be used for the report",
    ),
    RISK_ENGINE_READ_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "The risk engine cannot be read right now"),
    ;

    override val code: String get() = name
}
