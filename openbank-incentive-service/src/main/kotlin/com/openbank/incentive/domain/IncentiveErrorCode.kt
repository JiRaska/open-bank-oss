// SPDX-License-Identifier: Apache-2.0
package com.openbank.incentive.domain

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Incentive failures exposed through the shared typed error model (ADR-0326). */
enum class IncentiveErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    INCENTIVE_NOT_FOUND(ErrorCategory.NOT_FOUND, "The incentive resource does not exist"),
    INCENTIVE_CONFLICT(ErrorCategory.CONFLICT, "The incentive request conflicts with the current state"),
    ;

    override val code: String get() = name
}
