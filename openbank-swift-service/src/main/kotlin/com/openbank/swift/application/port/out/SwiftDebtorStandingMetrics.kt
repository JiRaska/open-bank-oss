// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.port.out

/** Counts debtor standing outcomes. No account, message or restriction detail is a label. */
interface SwiftDebtorStandingMetrics {
    fun record(outcome: DebtorStandingOutcome)
}

enum class DebtorStandingOutcome(val label: String) {
    ALLOWED("allowed"),
    REFUSED("refused"),
    UNAVAILABLE("unavailable"),

    /** No answer within the bounded retries: the message was rejected unsent. */
    EXHAUSTED("exhausted"),

    /** The scheme submission provably did not leave; the message is checked and submitted again. */
    REOPENED("submission-reopened"),

    /** The scheme message could not be checked: a fault of this service. The message starts over. */
    MESSAGE_CHECK_FAILED("message-check-failed"),

    /** One message's retry failed outside the check itself, for example on a database error. */
    RETRY_ERROR("retry-error"),
}
