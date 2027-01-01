// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.domain.error

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Why the loan book could not be captured although the caller's request was right. */
enum class AnaCreditErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    LOAN_BOOK_READ_DISABLED(ErrorCategory.CONFLICT, "Reading the loan book is switched off in this environment"),
    LOAN_CAPTURE_NOT_STORED(ErrorCategory.UNAVAILABLE, "The captured loan book could not be read back"),
    SOURCE_ANSWER_UNUSABLE(ErrorCategory.UPSTREAM_FAILURE, "A source's answer cannot be used for the return"),
    SOURCE_READ_UNAVAILABLE(ErrorCategory.UNAVAILABLE, "A source of the return cannot be read right now"),
    ;

    override val code: String get() = name
}
