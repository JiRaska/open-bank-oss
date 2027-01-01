// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.out

/** Where telling the customer about a rejected payment failed. */
enum class NoticeFailure {
    /** The notice run was not started. Nothing repeats this. */
    NOT_SCHEDULED,

    /** The owner of the debtor account could not be read. The run repeats it. */
    OWNER_UNAVAILABLE,

    /** The broker did not take the request. The run repeats it. */
    NOT_PUBLISHED,
}

fun interface RejectedNoticeMetricsPort {
    fun failed(at: NoticeFailure)
}
