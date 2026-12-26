// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.port.out

import java.util.UUID

/** What account-service said about debiting an account. Only [ALLOWED] may lead to a scheme submission. */
enum class DebtorStanding {
    ALLOWED,

    /** A definite answer: the account may not be debited, is not ACTIVE or does not exist. */
    REFUSED,

    /** No usable answer: unreachable, incomplete or contradictory response. */
    UNAVAILABLE,
}

/**
 * Reads whether the ordering customer's account may be debited (ADR-0374 D4). Every failure to get an
 * answer is [DebtorStanding.UNAVAILABLE].
 */
interface AccountStandingPort {
    suspend fun debtorStanding(accountId: UUID): DebtorStanding
}
