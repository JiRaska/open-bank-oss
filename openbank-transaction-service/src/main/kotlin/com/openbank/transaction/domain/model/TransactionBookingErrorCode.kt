// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.transaction.domain.model

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Booking refusals whose wire code a payment rail can recognise without reading the message. */
enum class TransactionBookingErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    TARGET_ACCOUNT_NOT_CREDITABLE(
        ErrorCategory.RULE_VIOLATION,
        "The target account cannot receive a credit",
    ),
    ;

    override val code: String get() = name
}
