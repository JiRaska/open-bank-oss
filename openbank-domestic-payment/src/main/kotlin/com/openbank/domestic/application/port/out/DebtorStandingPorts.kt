// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

/** What the check of the debtor account right before submission found (ADR-0374 D4). */
enum class DebtorStanding {
    MAY_DEBIT,
    MAY_NOT_DEBIT,

    /** No usable answer. It is neither permission to send nor a reason to refuse. */
    UNAVAILABLE,
}

/** Counts the checks before submission. Carries no payment, account or reason. */
interface DebtorStandingMetricsPort {
    fun recordCheck(standing: DebtorStanding)

    /** A payment was rejected because its last attempt still had no answer. */
    fun recordGivenUp()
}
