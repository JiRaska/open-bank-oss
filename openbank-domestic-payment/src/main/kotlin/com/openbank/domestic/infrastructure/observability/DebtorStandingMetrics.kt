// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.observability

import com.openbank.domestic.application.port.out.DebtorStanding
import com.openbank.domestic.application.port.out.DebtorStandingMetricsPort
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject

/**
 * Checks of the debtor account before submission (ADR-0374).
 *
 *  - `openbank_payment_debtor_standing_checks_total{rail, outcome}`: `may_debit|may_not_debit|unavailable`,
 *    one per check, so a payment that is retried counts once per attempt.
 *  - `openbank_payment_debtor_standing_given_up_total{rail}`: payments rejected without an answer.
 *
 * Registered at startup, so "none" reads as 0 and not as an absent series.
 */
@Startup
@ApplicationScoped
class DebtorStandingMetrics : DebtorStandingMetricsPort {

    @Inject
    lateinit var registryInstance: Instance<MeterRegistry>

    private var checks: Map<DebtorStanding, Counter> = emptyMap()
    private var givenUp: Counter? = null

    @PostConstruct
    fun register() {
        if (registryInstance.isResolvable) bindTo(registryInstance.get())
    }

    fun bindTo(registry: MeterRegistry) {
        checks = DebtorStanding.entries.associateWith { standing ->
            Counter.builder(CHECKS_METRIC)
                .tag(RAIL_TAG, RAIL)
                .tag("outcome", standing.name.lowercase())
                .description("Debtor account checks before a payment is submitted")
                .register(registry)
        }
        givenUp = Counter.builder(GIVEN_UP_METRIC)
            .tag(RAIL_TAG, RAIL)
            .description("Payments rejected unsent because the debtor standing could not be read")
            .register(registry)
    }

    override fun recordCheck(standing: DebtorStanding) {
        checks[standing]?.increment()
    }

    override fun recordGivenUp() {
        givenUp?.increment()
    }

    companion object {
        const val CHECKS_METRIC = "openbank.payment.debtor.standing.checks"
        const val GIVEN_UP_METRIC = "openbank.payment.debtor.standing.given.up"
        private const val RAIL_TAG = "rail"
        private const val RAIL = "DOMESTIC"
    }
}
