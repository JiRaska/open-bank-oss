// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.observability

import com.openbank.sepa.application.port.out.AccountStandingLookup
import com.openbank.sepa.application.port.out.DebtorStandingMetricsPort
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject

/**
 * `openbank_payment_debtor_standing_checks_total{rail, outcome}`: one per check before a submission. No
 * payment, account or reason is a label. `openbank_payment_debtor_standing_given_up_total{rail}`: one per
 * payment rejected without an answer. Registered at startup, so "none" reads as 0.
 */
@Startup
@ApplicationScoped
class DebtorStandingMetrics : DebtorStandingMetricsPort {
    @Inject
    lateinit var registryInstance: Instance<MeterRegistry>

    private var counters: Map<String, Counter> = emptyMap()
    private var givenUp: Counter? = null

    @PostConstruct
    fun register() {
        if (registryInstance.isResolvable) bindTo(registryInstance.get())
    }

    fun bindTo(registry: MeterRegistry) {
        counters = listOf(MAY_DEBIT, MAY_NOT_DEBIT, UNAVAILABLE).associateWith { outcome ->
            registry.counter(METRIC, "rail", "SEPA", "outcome", outcome)
        }
        givenUp = registry.counter(GIVEN_UP_METRIC, "rail", "SEPA")
    }

    override fun record(outcome: AccountStandingLookup) {
        val label = when (outcome) {
            is AccountStandingLookup.Known -> if (outcome.mayDebit) MAY_DEBIT else MAY_NOT_DEBIT
            is AccountStandingLookup.Unavailable -> UNAVAILABLE
        }
        counters[label]?.increment()
    }

    override fun recordGivenUp() {
        givenUp?.increment()
    }

    companion object {
        const val METRIC = "openbank.payment.debtor.standing.checks"
        const val GIVEN_UP_METRIC = "openbank.payment.debtor.standing.given.up"
        private const val MAY_DEBIT = "may_debit"
        private const val MAY_NOT_DEBIT = "may_not_debit"
        private const val UNAVAILABLE = "unavailable"
    }
}
