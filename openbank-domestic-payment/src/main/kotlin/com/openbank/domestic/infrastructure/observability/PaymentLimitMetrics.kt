// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.observability

import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitMetricsPort
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject

/**
 * Payment limit reservations before submission (ADR-0374 D5).
 *
 *  - `openbank_payment_limit_answers_total{rail, outcome}`: one per attempt.
 *  - `openbank_payment_limit_settlement_failures_total{rail}`: reservations left open.
 *
 * Registered at startup, so "none" reads as 0 and not as an absent series.
 */
@Startup
@ApplicationScoped
class PaymentLimitMetrics : PaymentLimitMetricsPort {

    @Inject
    lateinit var registryInstance: Instance<MeterRegistry>

    private var answers: Map<PaymentLimitAnswer, Counter> = emptyMap()
    private var settlementFailures: Counter? = null

    @PostConstruct
    fun register() {
        if (registryInstance.isResolvable) bindTo(registryInstance.get())
    }

    fun bindTo(registry: MeterRegistry) {
        answers = PaymentLimitAnswer.entries.associateWith { answer ->
            Counter.builder(ANSWERS_METRIC)
                .tag(RAIL_TAG, RAIL)
                .tag("outcome", answer.name.lowercase())
                .description("Payment limit answers before a payment is submitted")
                .register(registry)
        }
        settlementFailures = Counter.builder(SETTLEMENT_FAILURES_METRIC)
            .tag(RAIL_TAG, RAIL)
            .description("Payment limit reservations that could not be confirmed or released")
            .register(registry)
    }

    override fun recordAnswer(answer: PaymentLimitAnswer) {
        answers[answer]?.increment()
    }

    override fun recordSettlementFailed() {
        settlementFailures?.increment()
    }

    companion object {
        const val ANSWERS_METRIC = "openbank.payment.limit.answers"
        const val SETTLEMENT_FAILURES_METRIC = "openbank.payment.limit.settlement.failures"
        private const val RAIL_TAG = "rail"
        private const val RAIL = "DOMESTIC"
    }
}
