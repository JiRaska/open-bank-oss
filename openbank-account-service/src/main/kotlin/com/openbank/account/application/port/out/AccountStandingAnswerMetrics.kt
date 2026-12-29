// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import com.openbank.account.domain.model.AccountStatus

/** What one account read told its caller about standing. */
sealed interface StandingAnswer {
    data class Known(val mayDebit: Boolean, val mayCredit: Boolean) : StandingAnswer

    /** Standing could not be established. Its own value, so that it never counts as a "no". */
    data object Unavailable : StandingAnswer
}

/** Counts the standing answers of single-account reads as `openbank.account.standing.answers`. */
fun interface AccountStandingAnswerMetrics {
    fun record(status: AccountStatus, answer: StandingAnswer)
}
