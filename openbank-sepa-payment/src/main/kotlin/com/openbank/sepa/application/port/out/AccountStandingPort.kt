// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.out

import com.openbank.libs.fincrime.admission.UnavailableCause
import java.util.UUID

/** What account-service says about the debtor account, or that it gave no usable answer (ADR-0374 D4). */
sealed interface AccountStandingLookup {
    /** The reason for a refusal is deliberately not carried: nothing on this rail may store or show it. */
    data class Known(val mayDebit: Boolean) : AccountStandingLookup

    /** Neither "may debit" nor a refusal: an answer without a usable standing, or a failed call. */
    data class Unavailable(val cause: UnavailableCause) : AccountStandingLookup
}

interface AccountStandingPort {
    suspend fun debtorStanding(accountId: UUID): AccountStandingLookup
}

/** How one check before submission ended. */
enum class DebtorStanding { MAY_DEBIT, MAY_NOT_DEBIT, UNAVAILABLE }

interface DebtorStandingMetricsPort {
    fun record(outcome: DebtorStanding)

    /** A payment was rejected because its last attempt still had no answer. */
    fun recordGivenUp()
}
