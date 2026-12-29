// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.observability

import com.openbank.account.application.port.out.AccountStandingAnswerMetrics
import com.openbank.account.application.port.out.StandingAnswer
import com.openbank.account.domain.model.AccountStatus
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped

/**
 * `openbank.account.standing.answers{account_status,may_debit,may_credit}`. Every series is registered
 * at startup, so the first answer is an increase from 0 and not a series that appears at 1.
 */
@Startup
@ApplicationScoped
class MicrometerAccountStandingAnswerMetrics(registry: MeterRegistry) : AccountStandingAnswerMetrics {
    private val counters: Map<Pair<AccountStatus, StandingAnswer>, Counter> = AccountStatus.entries
        .flatMap { status -> ANSWERS.map { status to it } }
        .associateWith { (status, answer) ->
            Counter.builder(ANSWERS_METRIC)
                .description("Single-account reads by the standing they returned")
                .tag("service", "account")
                .tag("account_status", status.name.lowercase())
                .tag("may_debit", answer.tag { it.mayDebit })
                .tag("may_credit", answer.tag { it.mayCredit })
                .register(registry)
        }

    override fun record(status: AccountStatus, answer: StandingAnswer) {
        counters.getValue(status to answer).increment()
    }

    private fun StandingAnswer.tag(value: (StandingAnswer.Known) -> Boolean): String = when (this) {
        is StandingAnswer.Known -> value(this).toString()
        StandingAnswer.Unavailable -> UNAVAILABLE
    }

    companion object {
        const val ANSWERS_METRIC = "openbank.account.standing.answers"
        const val UNAVAILABLE = "unavailable"
        private val BOOLEANS = listOf(true, false)
        private val ANSWERS: List<StandingAnswer> =
            BOOLEANS.flatMap { debit -> BOOLEANS.map { credit -> StandingAnswer.Known(debit, credit) } } +
                StandingAnswer.Unavailable
    }
}
