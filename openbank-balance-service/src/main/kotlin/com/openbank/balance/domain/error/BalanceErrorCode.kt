// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.domain.error

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Direct-credit refusals whose wire code a caller can recognise without reading the message. */
enum class BalanceErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    ACCOUNT_NOT_CREDITABLE(
        ErrorCategory.RULE_VIOLATION,
        "The account cannot receive a credit",
    ),
    ACCOUNT_STANDING_UNAVAILABLE(
        ErrorCategory.UNAVAILABLE,
        "Account standing is temporarily unavailable",
    ),
    ;

    override val code: String get() = name
}
