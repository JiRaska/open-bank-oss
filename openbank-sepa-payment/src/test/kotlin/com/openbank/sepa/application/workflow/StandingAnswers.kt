// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.AccountStandingPort
import com.openbank.sepa.application.port.out.DebtorStanding
import com.openbank.sepa.application.port.out.DebtorStandingMetricsPort
import java.util.UUID

/** The shipped check over scripted account-service answers; counts the lookups and the outcomes. */
class StandingAnswers(private val answer: suspend (UUID) -> AccountStandingLookup) :
    AccountStandingPort,
    DebtorStandingMetricsPort {
    var lookups = 0
    var givenUp = 0
    val outcomes = mutableListOf<DebtorStanding>()

    override suspend fun debtorStanding(accountId: UUID): AccountStandingLookup {
        lookups++
        return answer(accountId)
    }

    override fun record(outcome: DebtorStanding) {
        outcomes += outcome
    }

    override fun recordGivenUp() {
        givenUp++
    }

    fun check() = DebtorStandingCheck(this, this)
}

fun fixedStanding(mayDebit: Boolean): DebtorStandingCheck =
    StandingAnswers { AccountStandingLookup.Known(mayDebit) }.check()
