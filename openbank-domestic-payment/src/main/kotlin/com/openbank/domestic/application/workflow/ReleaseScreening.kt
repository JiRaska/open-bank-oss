// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.workflow

import java.time.Duration

/** What the screening after a released fraud hold says about a payment that was not sent yet. */
enum class ReleaseScreening {
    CLEAR,

    /** A list entry may match: a case is open, and the payment is not sent. */
    REVIEW,

    /** A hit: the payment is rejected. */
    BLOCK,

    /** No answer. It is neither permission to send nor a reason to reject. */
    UNAVAILABLE,
}

/** How often a screening without an answer is asked for again. Workflow code: a change needs a version marker. */
internal object ReleaseScreeningPolicy {
    private const val REPEAT_INTERVAL_MINUTES = 15L
    val REPEAT_INTERVAL: Duration = Duration.ofMinutes(REPEAT_INTERVAL_MINUTES)
    const val MAX_REPEATS = 5
}
